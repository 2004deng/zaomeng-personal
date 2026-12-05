package top.wkbin.zaomeng.db

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import okio.Path.Companion.toPath
import top.wkbin.zaomeng.platform.platformIoDispatcher
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DocumentPrefixQueryTest {
    @Test
    fun `directory operations use bounded searches on the path index`() {
        val file = File.createTempFile("zaomeng-prefix-plan-", ".db").apply { deleteOnExit() }
        val driver = RecordingDriver()
        val db = getDatabaseBuilder(file.absolutePath.toPath())
            .setDriver(driver)
            .setQueryCoroutineContext(platformIoDispatcher)
            .build()
        try {
            val store = RoomDocumentStore(db)
            val directory = "/virtual/Book".toPath()
            val moved = "/virtual/Moved".toPath()
            store.writeBytes(directory / "chapter.json", "chapter".encodeToByteArray(), 1L)
            assertTrue(store.isDirectory(directory))
            assertEquals(listOf(directory / "chapter.json"), store.listFiles(directory))
            assertTrue(store.rename(directory, moved))
            store.deleteRecursively(moved)
        } finally {
            db.close()
        }

        val queries = driver.directoryQueries.toSet()
        assertEquals(3, queries.size, "Exercise existence, listing and recursive deletion SQL")
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            for (sql in queries) {
                val plan = connection.prepare("EXPLAIN QUERY PLAN $sql").use { statement ->
                    repeat(sql.count { it == '?' }) { index ->
                        statement.bindText(index + 1, if (index == 0) "/virtual/Book/" else "/virtual/Book0")
                    }
                    buildList { while (statement.step()) add(statement.getText(3)) }
                }
                assertTrue(
                    plan.any { it.contains("SEARCH documents") && it.contains("path>?") && it.contains("path<?") },
                    "Directory SQL must bound the path index instead of scanning: $sql -> $plan",
                )
            }
        }
    }

    @Test
    fun `directory boundaries preserve case special characters and Unicode during rename and delete`() {
        val file = File.createTempFile("zaomeng-prefix-scope-", ".db").apply { deleteOnExit() }
        val db = buildZaomengDatabase(getDatabaseBuilder(file.absolutePath.toPath()))
        try {
            val store = RoomDocumentStore(db)
            val root = "/virtual/书卷".toPath()
            val directory = root / "Book_%!😀"
            val sibling = root / "book_%!😀" / "lower.json"
            val upperBoundary = root / "Book_%!😀0" / "sibling.json"
            val wildcardSibling = root / "Book_100!😀" / "wildcard.json"
            val exactUpperBoundary = root / "Book_%!😀0"
            val child = directory / "章节" / "第一章.json"
            val moved = root / "Moved_%!😀"
            val movedSibling = root / "moved_%!😀" / "keep.json"
            store.writeBytes(child, "chapter".encodeToByteArray(), 1L)
            for (path in listOf(sibling, upperBoundary, wildcardSibling, exactUpperBoundary, movedSibling)) {
                store.writeBytes(path, "keep".encodeToByteArray(), 2L)
            }

            assertEquals(listOf(directory / "章节"), store.listFiles(directory))
            assertTrue(store.rename(directory, moved))
            assertFalse(store.exists(directory))
            assertFalse(store.isDirectory(directory))
            assertEquals("chapter", store.readBytes(moved / "章节" / "第一章.json")?.decodeToString())
            store.deleteRecursively(moved)
            assertFalse(store.exists(moved))
            assertFalse(store.isDirectory(moved))
            for (path in listOf(sibling, upperBoundary, wildcardSibling, exactUpperBoundary, movedSibling)) {
                assertEquals("keep", store.readBytes(path)?.decodeToString(), "Must preserve $path")
            }
        } finally {
            db.close()
        }
    }

    private class RecordingDriver(
        private val delegate: SQLiteDriver = BundledSQLiteDriver(),
    ) : SQLiteDriver by delegate {
        val directoryQueries = ConcurrentLinkedQueue<String>()

        override fun open(fileName: String): SQLiteConnection {
            val connection = delegate.open(fileName)
            return object : SQLiteConnection by connection {
                override fun prepare(sql: String): SQLiteStatement {
                    if (sql.contains("FROM documents WHERE path") && !sql.contains("path =")) {
                        directoryQueries.add(sql)
                    }
                    return connection.prepare(sql)
                }
            }
        }
    }
}
