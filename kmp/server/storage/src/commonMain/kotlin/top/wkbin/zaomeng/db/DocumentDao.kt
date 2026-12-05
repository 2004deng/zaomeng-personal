package top.wkbin.zaomeng.db

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query

/**
 * 文档表 DAO：按前缀模拟目录列举/递归删除。
 *
 * 目录查询使用 BINARY 主键上的半开区间 [prefix, prefixEnd)，避免 LIKE 的扫描和大小写折叠。
 */
@Dao
interface DocumentDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(document: DocumentEntity)

    @Query("SELECT bytes FROM documents WHERE path = :path")
    suspend fun bytesOf(path: String): ByteArray?

    @Query("SELECT updated_at FROM documents WHERE path = :path")
    suspend fun updatedAtOf(path: String): Long?

    @Query("SELECT length(bytes) FROM documents WHERE path = :path")
    suspend fun fileSizeOf(path: String): Long?

    @Query("SELECT updated_at || '-' || length(bytes) FROM documents WHERE path = :path")
    suspend fun fileVersionOf(path: String): String?

    @Query("SELECT EXISTS(SELECT 1 FROM documents WHERE path = :path)")
    suspend fun exists(path: String): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM documents WHERE path >= :prefix AND path < :prefixEnd)")
    suspend fun existsUnder(prefix: String, prefixEnd: String): Boolean

    @Query("SELECT path FROM documents WHERE path >= :prefix AND path < :prefixEnd")
    suspend fun pathsUnder(prefix: String, prefixEnd: String): List<String>

    @Query("DELETE FROM documents WHERE path = :path")
    suspend fun delete(path: String)

    @Query("DELETE FROM documents WHERE path >= :prefix AND path < :prefixEnd")
    suspend fun deleteUnder(prefix: String, prefixEnd: String)
}
