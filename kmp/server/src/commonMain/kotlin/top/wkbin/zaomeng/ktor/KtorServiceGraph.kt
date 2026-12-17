package top.wkbin.zaomeng.ktor

import top.wkbin.zaomeng.platform.ServerPlatform
import top.wkbin.zaomeng.db.DomainStore
import top.wkbin.zaomeng.db.RoomDocumentStore
import top.wkbin.zaomeng.db.buildZaomengDatabase
import top.wkbin.zaomeng.ktor.services.*
import top.wkbin.zaomeng.ktor.services.agent.AgentRunner
import top.wkbin.zaomeng.ktor.services.agent.AgentService
import top.wkbin.zaomeng.ktor.services.agent.CustomizationTools

/** Application-scoped Ktor services. Routes receive dependencies from this graph. */
class KtorServiceGraph(platform: ServerPlatform) {
    // 定制对话：模型决定动作，工具改定制覆盖层。
    private val database = buildZaomengDatabase(platform.databaseBuilder())
    private val documentStore = RoomDocumentStore(database)
    val storage = StorageService(
        platform.dataRoot,
        documentStore,
        DomainStore(platform.dataRoot, database.domainDao(), documentStore),
    )
    val modelRequests = ModelRequestDiagnostics()
    val diagnostics = DiagnosticsService(storage.getStorageRoot(), storage, modelRequests)
    val modelApiKeys = ModelApiKeyService(platform.secureStore())
    val customization = CustomizationService(storage)
    val promptLoader = PromptLoader(OverridingPromptSource(platform.promptSource, customization))
    val llm = LlmClient(modelApiKeys, storage, requestDiagnostics = modelRequests)
    val images = ImageGenerationService(
        storage = storage,
        apiKey = {
            modelApiKeys.getApiKey(storage.readModelSettings()?.activeProfileId?.ifBlank { "default" } ?: "default")
        },
    )
    val imageAssets = ImageAssetService(
        storage = storage,
        generateImage = { prompt, size -> images.generate(prompt, size) },
    )
    val agent = AgentService(
        model = AgentRunner(llm)::complete,
        tools = CustomizationTools.build(customization),
    )
    val characterDiscovery = CharacterDiscoveryService { messages ->
        val response = llm.chatCompletion(
            messages = messages,
            temperature = 0.1,
            // 给推理模型足够的空间输出最终 JSON；实际值仍受用户档案 maxTokens 硬上限约束。
            maxTokens = 4_096,
            requireJsonObject = true,
            context = top.wkbin.zaomeng.ktor.services.LlmRequestContext(task = "character.discovery"),
        )
        top.wkbin.zaomeng.ktor.services.characterDiscoveryContent(response.choices.firstOrNull())
    }
    val worldMemory = WorldMemoryService(storage)
    val originalKnowledge = OriginalKnowledgeService(storage)
    val plugins = PluginService(storage, top.wkbin.zaomeng.plugins.builtin.BuiltinPlugins.all)
    val pluginRules = PluginRuleEngine(storage, plugins)
    val replyOperations = DialogueReplyOperationCoordinator(storage)
    val projections = SessionProjectionService(storage, llm, promptLoader)
    val historyRetrieval = DialogueHistoryRetrievalService(storage, llm, promptLoader)
    val dialogue = DialogueService(
        storage,
        llm,
        promptLoader,
        worldMemory,
        pluginRules,
        replyOperations,
        projections,
        historyRetrieval,
        imageAssets = imageAssets,
    )
    val dialogueStream = DialogueStreamService(storage, llm, promptLoader, dialogue, replyOperations, projections)
    val suggestions = SuggestionsService(storage, llm, promptLoader)
    val dialogueAdvanced = DialogueAdvancedService(storage, llm, promptLoader, dialogue, projections)
    val sessionManagement = SessionManagementService(storage, dialogue, worldMemory, projections, imageAssets = imageAssets)
    val distillExecutor = DistillExecutor(storage, llm, promptLoader, originalKnowledge)
    val runManagement = RunManagementService(storage, distillExecutor, dialogue)
    val runPackages = RunPackageService(storage)
    val settingsManagement = SettingsManagementService(storage, modelApiKeys)
    val chapter = ChapterService(storage, llm, promptLoader)
    val chapterManagement = ChapterManagementService(
        storage,
        sessionManagement,
        llm,
        promptLoader,
        projections,
        imageAssets = imageAssets,
    )
    val cards = CardsService(storage, llm, promptLoader)
    val cardsManagement = CardsManagementService(storage)
    val relations = RelationsService(storage)
    val persona = PersonaService(storage, llm, promptLoader, relations)
    val runOperations = RunOperationsService(
        storage,
        runManagement,
        runPackages,
        distillExecutor,
    )
    val pluginHost = PluginHostImpl(storage, llm, dialogueAdvanced, suggestions, plugins, projections)
    val pluginOperations = PluginOperationsService(storage, plugins, pluginHost)
    val pluginBuilder = PluginBuilderService { messages ->
        llm.chatCompletion(
            messages = messages,
            temperature = 0.2,
            maxTokens = 1_600,
            requireJsonObject = true,
        ).choices.firstOrNull()?.message?.content.orEmpty()
    }

    init {
        // Distillation jobs are process-local coroutines. If the backend was restarted,
        // a persisted "running" manifest no longer has a worker behind it; expose it as
        // an interruptible run so the existing resume flow can recover it.
        distillExecutor.markPersistedRunsInterrupted()
        dialogue.recoverDerivedOperations()
    }
}
