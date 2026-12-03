package com.gokularun.atlas

import android.app.Application
import android.content.ComponentCallbacks2
import android.net.Uri
import android.util.Log
import com.gokularun.atlas.R
import com.gokularun.atlas.voice.ondevice.OnDeviceEngines
import com.gokularun.atlas.cap.phone.PhoneServices
import com.gokularun.atlas.cap.sandbox.AndroidSandbox
import com.gokularun.atlas.cap.sandbox.AttachmentLimits
import com.gokularun.atlas.cap.sandbox.Attachments
import com.gokularun.atlas.cap.sandbox.RuntimePreparer
import com.gokularun.atlas.cap.sandbox.SandboxDirs
import com.gokularun.atlas.cap.sandbox.SandboxOwner
import com.gokularun.atlas.cap.sandbox.SandboxState
import com.gokularun.atlas.cap.sandbox.ShareExporter
import com.gokularun.atlas.cap.sandbox.SkillsSync
import com.gokularun.atlas.cap.sandbox.WorkspaceKey
import com.gokularun.atlas.cap.web.SiteRegistry
import com.gokularun.atlas.cap.web.WebFiles
import com.gokularun.atlas.cap.web.WebOwner
import com.gokularun.atlas.cap.web.cdp.WebDevtools
import com.gokularun.atlas.capsule.AppForeground
import com.gokularun.atlas.capsule.CapsuleController
import com.gokularun.atlas.chat.AndroidBranchWorkspace
import com.gokularun.atlas.chat.AutoArchive
import com.gokularun.atlas.chat.ConversationDeleter
import com.gokularun.atlas.chat.ConversationStore
import com.gokularun.atlas.chat.CurrentChat
import com.gokularun.atlas.chat.ProjectDeleter
import com.gokularun.atlas.chat.ProjectStore
import com.gokularun.atlas.chat.SharedDraftStore
import com.gokularun.atlas.chat.WorkspaceResolver
import com.gokularun.atlas.frontdesk.DeskRegistry
import com.gokularun.atlas.task.ConfirmationNotifier
import com.gokularun.atlas.core.agent.TaskState
import com.gokularun.atlas.core.cap.sandbox.SandboxStatus
import com.gokularun.atlas.core.run.Outbox
import com.gokularun.atlas.core.run.RunStore
import com.gokularun.atlas.core.model.usage.UsageLedger
import com.gokularun.atlas.core.workspace.SandboxTree
import com.gokularun.atlas.i18n.AppLanguage
import com.gokularun.atlas.i18n.ResourceTexts
import com.gokularun.atlas.i18n.UiText
import com.gokularun.atlas.i18n.tr
import com.gokularun.atlas.memory.AppLearningActions
import com.gokularun.atlas.memory.MemoryRuntime
import com.gokularun.atlas.record.DetailedTraces
import com.gokularun.atlas.knowledge.FileRouteStore
import com.gokularun.atlas.settings.ApprovalControl
import com.gokularun.atlas.settings.ApprovalStore
import com.gokularun.atlas.settings.FeatureFlags
import com.gokularun.atlas.settings.ProviderStore
import com.gokularun.atlas.settings.proactiveTarget
import com.gokularun.atlas.settings.proactiveTargeted
import com.gokularun.atlas.settings.ttsModel
import com.gokularun.atlas.task.FileChildRunStore
import com.gokularun.atlas.task.FileOutboxStore
import com.gokularun.atlas.task.FileRunStateStore
import com.gokularun.atlas.task.LocalChannel
import com.gokularun.atlas.task.RemoteTaskHub
import com.gokularun.atlas.task.ResourceScheduler
import com.gokularun.atlas.task.RunRecovery
import com.gokularun.atlas.task.TaskCenterState
import com.gokularun.atlas.task.TaskEnvironment
import com.gokularun.atlas.task.TaskRecovery
import com.gokularun.atlas.task.TaskService
import com.gokularun.atlas.task.TriggerOutcomes
import com.gokularun.atlas.task.TriggerRuntime
import com.gokularun.atlas.teach.TeachRuntime
import com.gokularun.atlas.chat.ui.AttachFiles
import com.gokularun.atlas.chat.ui.ChatCopy
import com.gokularun.atlas.chat.ui.ChatViewModel
import com.gokularun.atlas.chat.ui.TaskActions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * App 容器:进程里共用的服务都在这里建一份,经各自的 Owner 接口交给安卓入口(界面、服务、广播、provider),
 * 其余代码经构造参数拿到。助手进程(HelperMain、ShellService)没有这个对象,不用这里的任何服务。
 */
class AtlasApp : Application(), WebOwner, SandboxOwner, TaskEnvironment.Owner, PhoneServices.Owner,
    MemoryRuntime.Owner, ProviderStore.Owner, FileRouteStore.Owner, TaskRecovery.Owner,
    com.gokularun.atlas.settings.VoiceSettings.Owner {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 比页面长寿的作用域:页面销毁后仍要跑完的收尾(如通话转写写回)放这里。 */
    val appScope: CoroutineScope get() = scope

    /** 手机能力的服务:内置助手、共用的 shell 连接、配对、「去设置」提示。 */
    override val phone: PhoneServices by lazy { PhoneServices(this) }

    /** 网页标签的 DevTools 会话入口:整个进程一份;连不上时经内置助手代连。 */
    override val webDevtools: WebDevtools by lazy { WebDevtools(phone.hub::openDevtoolsSocket) }

    /** 各任务的标签池共用的标签总数上限。 */
    val resources = ResourceScheduler()
    val detailedTraces by lazy { DetailedTraces(this) }

    val remoteTasks by lazy { RemoteTaskHub(this) }
    internal fun workflowInterrupted(attemptId: String) {
        scope.launch(Dispatchers.IO) { workflows.complete(attemptId, false, "", "interrupted") }
    }
    /** 这一步到了任务服务门口用户已暂停了 Atlas:记失败,流程停在待确认,恢复后由用户决定。 */
    internal fun workflowPaused(attemptId: String) {
        scope.launch(Dispatchers.IO) { workflows.complete(attemptId, false, "", com.gokularun.atlas.core.run.PauseFlag.REASON) }
    }
    val workflows by lazy {
        com.gokularun.atlas.workflow.WorkflowRuntime(
            com.gokularun.atlas.workflow.WorkflowStore(
                java.io.File(filesDir, com.gokularun.atlas.workflow.WorkflowStore.FILE),
                com.gokularun.atlas.settings.KeystoreKeyCipher("atlas-workflows"),
            ),
            com.gokularun.atlas.settings.AtlasPause.get(this),
        ) { dispatch -> TaskService.startWorkflow(this, dispatch.attemptId) }
    }


    /** 通话功能：设置页负责开关与凭证；CallRuntime 是本地状态与实时语音的宿主，AndroidPhoneCallPort 是交给模型的工具入口。 */
    private val callRuntime = lazy { com.gokularun.atlas.calls.CallRuntime(this) }
    val calls by callRuntime
    internal val runningCalls get() = if (callRuntime.isInitialized()) calls else null
    val callPort by lazy { com.gokularun.atlas.calls.AndroidPhoneCallPort(calls) }

    /** 手机数据工具(短信、通话记录、联系人、日历、健康、设置……)的 App 侧实现。 */
    val phoneData by lazy {
        val phone = com.gokularun.atlas.cap.phone.PhoneServices.of(this)
        com.gokularun.atlas.cap.phonedata.AndroidPhoneData(this, { phone.shellManager.commandRunner }, { phone.hub.shell.value })
    }

    /** Web 控制台读的对话与运行中任务;只读,不参与任务执行。 */
    val remoteCompanion by lazy {
        com.gokularun.atlas.chat.RemoteConversationReader(conversations) { taskState.runs.value }
    }

    /** 微信渠道：凭证、监听和渠道适配器整个进程一份；任务仍由 TaskService 执行。 */
    val wechat by lazy {
        com.gokularun.atlas.wechat.WechatRuntime(this,
            com.gokularun.atlas.wechat.WechatStore(java.io.File(filesDir, "wechat"),
                com.gokularun.atlas.settings.KeystoreKeyCipher("atlas-wechat-account")))
    }

    /** 本机授权的主屏唤醒/解锁；电脑连接和无人值守定时任务共用同一条确定性流程。 */
    val deviceAccess by lazy { com.gokularun.atlas.device.AndroidDeviceAccess(this) { phone.hub.shell.value } }

    /**
     * 电脑连接(MCP):开关、访问令牌(和服务商的 Key 一样加密存)、监听。局域网那种默认关着;
     * USB 那种由电脑经 adb 打开,只到这次关机为止(开机编号和 shell 里 `settings get global boot_count` 读到的一样)。
     */
    val mcp by lazy {
        val settingsDir = java.io.File(filesDir, "settings")
        val settings = com.gokularun.atlas.settings.McpSettings(settingsDir, com.gokularun.atlas.settings.KeystoreKeyCipher("atlas-mcp-token"))
        val history = com.gokularun.atlas.task.PhoneHistory(conversations, com.gokularun.atlas.record.RunStore(this), detailedTraces.store,
            allowed = { settings.historyEnabled.value }, live = { remoteTasks.list(100) })
        com.gokularun.atlas.mcp.McpRuntime(this, settings,
            com.gokularun.atlas.settings.McpUsbSettings(settingsDir,
                bootId = { android.provider.Settings.Global.getString(contentResolver, android.provider.Settings.Global.BOOT_COUNT) ?: "null" },
                infoFile = { getExternalFilesDir(null)?.let { java.io.File(it, com.gokularun.atlas.core.mcp.McpUsb.INFO_FILE) } },
                migrateTaskOwner = remoteTasks::migrateUsbOwner),
            remoteTasks, deviceAccess,
            com.gokularun.atlas.settings.RelaySettings(settingsDir, com.gokularun.atlas.settings.KeystoreKeyCipher("atlas-remote-relay")),
            history, callPort, remoteCompanion)
    }
    val childRuns by lazy { FileChildRunStore(java.io.File(filesDir, "children-v3.json")) }

    /** 外部 MCP server 的设置(与「连接电脑」的 inbound 设置分开)。 */
    val mcpServers by lazy {
        com.gokularun.atlas.settings.McpServerStore(
            java.io.File(filesDir, "settings"),
            com.gokularun.atlas.settings.KeystoreKeyCipher("atlas-mcp-servers"),
            stdio = com.gokularun.atlas.core.cap.mcp.McpStdioLauncher { workspace, argv, environment ->
                val process = AndroidSandbox(this, SandboxState.get(this)).openProcess(workspace, argv, null, environment)
                object : com.gokularun.atlas.core.cap.mcp.McpStdioProcess {
                    override val stdin get() = process.stdin
                    override val stdout get() = process.stdout
                    override val stderr get() = process.stderr
                    override fun close() = process.close()
                }
            },
            catalog = com.gokularun.atlas.settings.McpCatalogAssets.load(this),
            packageProvisioner = com.gokularun.atlas.mcp.McpPackageManager(AndroidSandbox(this, SandboxState.get(this))),
        )
    }
    /** 已安装的插件:zip 安装、启停与只读技能;任务开始时给技能目录一份固定快照。 */
    val plugins by lazy {
        com.gokularun.atlas.plugin.PluginRegistry(filesDir, scope,
            log = { msg, e -> Log.w("AtlasPlugin", msg, e) })
    }

    /** 人格:命名的自定义提示词层,存在 settings 目录;不加密,不含密钥。 */
    val personas by lazy { com.gokularun.atlas.settings.PersonaStore(java.io.File(filesDir, "settings")) }
    override val tabBudget get() = resources.tabBudget

    /** 任务结束后留在后台接着运行的那一页;关掉时在来源对话那一轮记下原因(对话页那一轮下面显示「后台网页已关闭」)。 */
    override val pageKeeper: com.gokularun.atlas.cap.web.PageKeeper by lazy {
        com.gokularun.atlas.cap.web.PageKeeper(this, tabBudget).also { k ->
            k.onClosed = { p, reason ->
                p.runId?.let { runId ->
                    scope.launch(Dispatchers.IO) {
                        runCatching { conversations.updateTurn(p.conversationId, runId) { it.copy(keptPageClosed = reason.wire) } }
                            .onFailure { android.util.Log.w("AtlasApp", "could not note the kept page closing", it) }
                    }
                }
            }
        }
    }

    /** 记忆、个人技能、开关与结果卡片提示。 */
    override val memory: MemoryRuntime by lazy { MemoryRuntime(this) }

    /** 本机的 token 用量账本:经模型配置建出的每个模型的每次调用都记在这里。 */
    val usage: UsageLedger by lazy { UsageLedger(java.io.File(filesDir, "usage-v1.json")) }

    /** 模型配置与 Key;建出的模型都套上计量,记到 [usage]。 */
    override val providers: ProviderStore by lazy {
        ProviderStore.create(this, usage, "Atlas/${BuildConfig.VERSION_NAME}", usage::providerTokensToday,
            proactiveUsage = usage::proactiveTokensToday, proactiveLimit = { FeatureFlags.get(this).proactiveDailyTokenBudget() },
            proactiveCalls = usage::proactiveCallsToday,
            externalConfigReferences = {
                conversations.referencedModelConfigIds() +
                    com.gokularun.atlas.voice.model.VoiceModelEnvironment.referencedThinkConfigIds(this)
            },
        ).also { store ->
            voiceSettings.reconcileTtsChoice(store)
            scope.launch(Dispatchers.Main.immediate) {
                store.providers.collect { voiceSettings.reconcileTtsChoice(store) }
            }
        }
    }

    /** 语音转文字的选择:整个进程一份,设置页改了输入框立刻看得到(两份实例互相看不到对方的 set)。 */
    val speech: com.gokularun.atlas.voice.SpeechSettings by lazy { com.gokularun.atlas.voice.SpeechSettings.get(this) }

    /** 语音输入的入口,输入框和悬浮胶囊共用。 */
    val voice: com.gokularun.atlas.voice.VoiceInput by lazy { com.gokularun.atlas.voice.VoiceInput(this, speech, providers) }

    /** 用 ChatGPT 登录:跑在 App 的作用域里,期间开前台服务撑住进程(见 [com.gokularun.atlas.settings.ChatGptSignIns])。 */
    val chatGptSignIn by lazy {
        com.gokularun.atlas.settings.ChatGptSignIns(scope,
            keepAlive = { com.gokularun.atlas.settings.ChatGptSignInService.start(this) },
            log = { msg, e -> Log.w("AtlasChatGpt", msg, e) })
    }

    /** 经验路线。 */
    override val routes: FileRouteStore by lazy { FileRouteStore.create(this) }

    /** 异常退出后留下的系统改动的恢复;在跑的任务登记在这里。 */
    override val taskRecovery: TaskRecovery by lazy { TaskRecovery(this, phone.sharedShell) }

    /** 运行账本与送达账本:整个进程一份,任务服务和启动时的恢复共用(同一个文件不能有两份实例)。 */
    val runStore: RunStore by lazy { FileRunStateStore(java.io.File(filesDir, "runs-v3.json")) }
    val outbox: Outbox by lazy { Outbox(FileOutboxStore(java.io.File(filesDir, "outbox-v3.json"))) }

    /** 同对话下一件任务的持久队列:用户明确排队的和引导 fallback 都在这里,任务服务与界面共用。 */
    val followUpQueue: com.gokularun.atlas.task.FollowUpQueue by lazy {
        com.gokularun.atlas.task.FollowUpQueue(
            com.gokularun.atlas.task.FileFollowUpQueueStore(java.io.File(filesDir, "followups-v1.json")),
        )
    }

    /** 没结束的运行的善后(标中断、补送、告知):进程里只做一次,App 启动和任务服务启动都调它。 */
    val runRecovery: RunRecovery by lazy {
        val app = this
        fun localChannel(scheduled: Boolean) = LocalChannel { _, delivery ->
            TaskService.ensureChannels(app)
            TaskService.notifyDelivery(app, delivery, TaskService.nextResultId(), scheduled)
        }
        val local = localChannel(scheduled = false)
        val labels = com.gokularun.atlas.ui.ToolLabels(com.gokularun.atlas.core.assembly.knownTools())
        RunRecovery(runStore, outbox, { id -> if (id == LocalChannel.ID) local else wechat.channelFor(id) }, object : TriggerOutcomes {
            override fun interrupted(key: String, reason: String) = TriggerRuntime.interrupted(app, key, reason)
            override fun delivered(key: String) = TriggerRuntime.delivered(app, key)
            override fun actionFailed(key: String, reason: String) = TriggerRuntime.actionFailed(app, key, reason)
        }, conversations, scope, records = com.gokularun.atlas.record.RunStore(app).reader(), label = labels::label,
            appLabel = { com.gokularun.atlas.task.ConfirmationNotifier.appLabel(app, it) },
            languageTag = { com.gokularun.atlas.i18n.AppLanguage.resolved(app).tag },
            scheduledLocalChannel = localChannel(scheduled = true))
    }

    /** 站点登记表(登录过的网站等):设置页和标签池共用。 */
    override val webSites: SiteRegistry by lazy { SiteRegistry(java.io.File(filesDir, "web")) }

    /** `files/sandbox/` 的树锁:安装、重置、命令、下载、附件都在它的许可里写。 */
    override val sandboxTree = SandboxTree()

    /** 任务从 App 拿的模型来源、评测钩子、屏幕画面的开关。 */
    override val tasks = TaskEnvironment()

    /** 沙箱状态:安装服务更新的,设置页与 Agent 看到的是同一份。 */
    override val sandboxState: SandboxState by lazy { SandboxState(this) }

    /** 对话记录:整个进程一份,任务服务、聊天界面、结果卡片的按钮共用。 */
    val conversations: ConversationStore by lazy { ConversationStore(this) }

    /**
     * 电话里还没回的请示:问题写进所属会话,主人在会话里或通知里回,先到的算数。
     * 写会话放在一条单独的 IO 线上,问题和回答按先后落盘。
     */
    val ownerQuestions: com.gokularun.atlas.calls.OwnerQuestions by lazy {
        val io = kotlinx.coroutines.Dispatchers.IO.limitedParallelism(1)
        com.gokularun.atlas.calls.OwnerQuestions(
            write = { id, turn -> scope.launch(io) { runCatching { conversations.append(id, turn) } } },
            askedLine = { question, notified ->
                tr(R.string.calls_owner_ask_line, question) + if (notified) "" else "\n" + tr(R.string.calls_owner_ask_notify_off)
            },
            answeredLine = { tr(R.string.calls_owner_ask_answered) },
            withdrawnLine = { tr(R.string.calls_owner_ask_withdrawn) },
        )
    }

    /** 项目定义:整个进程一份。 */
    val projects: ProjectStore by lazy { ProjectStore(this) }

    /** 对话编号到工作区的解析器(不依赖 [chat] 避免循环 lazy)。 */
    val workspaceResolver: WorkspaceResolver by lazy { WorkspaceResolver(conversations, projects) }

    /** 系统分享尚未发送的草稿和它的私有附件副本。 */
    val sharedDrafts: SharedDraftStore by lazy { SharedDraftStore(java.io.File(filesDir, "shared-drafts")) }

    /** 用户自己打开的终端(按工作区):只从界面进,不交给任何任务,也不写运行记录。 */
    val terminals: com.gokularun.atlas.terminal.TerminalHub by lazy {
        com.gokularun.atlas.terminal.TerminalHub(this, conversations, projects)
    }

    /** 删项目:停掉旗下对话的当前任务、删除项目内对话与项目定义,并清掉共享工作区 `p-<id>`。 */
    val projectDeleter: ProjectDeleter by lazy {
        val app = this
        ProjectDeleter(
            projects, conversations, taskState.activeConversations,
            cancelTasks = { id -> taskState.runs.value.filter { it.conversationId == id }.forEach { TaskService.cancel(app, it.key) } },
            schedulesOf = { id -> TriggerRuntime.list(app).filter { it.threadId == id }.map { it.id } },
            deleteProjectWorkspace = { pid -> SandboxDirs(app).deleteWorkspace(WorkspaceKey.Project(pid)) },
            forgetRemoteTasks = { id ->
                if (com.gokularun.atlas.core.remote.RemoteTaskService.isConversation(id)) remoteTasks.forget(id)
            },
            onDeleted = { pid, ids ->
                val imports = com.gokularun.atlas.task.DeviceImportStore.get(app)
                imports.removeWorkspace(WorkspaceKey.Project(pid).wire)
                ids.forEach(imports::removeConversation)
            },
        )
    }

    private val deskRegistry = lazy { DeskRegistry(this) }

    /** 每条会话一个常驻前台:聊天页、语音通话等入口从这里拿同一个前台、它的工具执行器和背景。 */
    val desks: DeskRegistry by deskRegistry

    /**
     * 给任务服务问的:运行 runKey 以 end 收尾时,是不是有前台正跟着这次运行、会把结局说出来(见 [DeskRegistry.reportsEnding]);
     * 是的话任务不再自己发「任务完成」。一个前台都还没建过时不为这一问去建。
     */
    val deskReportsEnding: (runKey: String, end: TaskState) -> Boolean =
        { runKey, end -> deskRegistry.isInitialized() && desks.reportsEnding(runKey, end) }

    /** 删对话(侧栏长按):停掉它的当前任务并删工作区(同项目对话保留共享工作区),保留定时任务。 */
    val conversationDeleter: ConversationDeleter by lazy {
        val app = this
        ConversationDeleter(
            conversations, taskState.activeConversations,
            forgetRemoteTasks = { id ->
                if (com.gokularun.atlas.core.remote.RemoteTaskService.isConversation(id)) remoteTasks.forget(id)
            },
            cancelTasks = { id -> taskState.runs.value.filter { it.conversationId == id }.forEach { TaskService.cancel(app, it.key) } },
            schedulesOf = { id -> TriggerRuntime.list(app).filter { it.threadId == id }.map { it.id } },
            deleteWorkspace = { id ->
                // 工作区里有附件、用户发来的屏幕、任务写的文件;沙箱里的命令碰得到这里,和命令、导入、重置互斥着删
                SandboxDirs(app).deleteWorkspace(WorkspaceKey.Conversation(id))
            },
            isSharedWorkspace = { id -> workspaceResolver.isShared(id) },
            onDeleted = { id -> com.gokularun.atlas.task.DeviceImportStore.get(app).removeConversation(id) },
        )
    }

    /** 用户发来的屏幕(跟着各自的对话存在工作区里)。 */
    val userScreens: com.gokularun.atlas.chat.UserScreenFiles by lazy { com.gokularun.atlas.chat.UserScreenFiles(this) }

    /** 全局的询问 / 自主:整个进程一份,设置页和各任务共用。 */
    val approvals: ApprovalStore by lazy { ApprovalStore(java.io.File(filesDir, "approvals.json")) }

    val appAccess: com.gokularun.atlas.settings.AppAccessStore by lazy {
        com.gokularun.atlas.settings.AppAccessStore(java.io.File(filesDir, "app-access.json"))
    }

    // 要写在 [proactive] 前面:委托在构造时按声明顺序取
    private val proactiveLazy = lazy {
        com.gokularun.atlas.proactive.ProactiveRuntime.create(this,
            { com.gokularun.atlas.proactive.AppGate.of(appAccess.current()) },
            appAccess.state.map { com.gokularun.atlas.proactive.AppGate.of(it) }.distinctUntilChanged(),
            com.gokularun.atlas.proactive.TriageHooks(
            target = { providers.proactiveTarget() }, model = { call -> providers.proactiveTargeted(call) },
            tokensToday = { usage.proactiveTokensToday() }, callsToday = { usage.proactiveCallsToday() },
            usageVersion = { usage.version }, busy = taskState.busy,
        ),
            // 小应用的通知数据来源开着时监听要一直连着(主动能力关着、锁屏时也是)
            keepBound = { com.gokularun.atlas.miniapp.NoticeFeedListener.keepBound(this) },
        ) { phone.shellManager.commandRunner }
    }

    /** 主动能力:通知白名单、监听与本机收件箱。 */
    val proactive by proactiveLazy

    /** [proactive] 建过没有。通知监听在主动能力关着、又还没建过时不为通知数据来源把它建起来。 */
    val proactiveCreated: Boolean get() = proactiveLazy.isInitialized()

    /** 首页推荐任务。文件还不存在时,由界面用当前语言的内置示例初始化一次。 */
    val recommendedTasks: com.gokularun.atlas.settings.RecommendedTaskStore by lazy {
        com.gokularun.atlas.settings.RecommendedTaskStore(java.io.File(filesDir, com.gokularun.atlas.settings.RecommendedTaskStore.FILE))
    }

    val savedChecklists by lazy {
        com.gokularun.atlas.chat.SavedChecklistStore(
            java.io.File(filesDir, com.gokularun.atlas.chat.SavedChecklistStore.FILE),
            com.gokularun.atlas.settings.KeystoreKeyCipher("atlas-saved-checklists"),
        )
    }

    /** 全局的询问 / 自主和各任务自己的那一份;开发者选项里的「自主模式」经它改。 */
    val approvalControl: ApprovalControl by lazy { ApprovalControl(approvals) }

    /** 各 Run 的队列与展示状态跟 App 进程走，Service 重建时继续使用同一份。 */
    val taskState: TaskCenterState by lazy {
        TaskCenterState(getSystemService(android.app.ActivityManager::class.java).isLowRamDevice)
    }

    /** 长期个人主会话与其独立任务，由进程持有。 */
    val personal by lazy { com.gokularun.atlas.personal.PersonalRuntime(this) }

    /** Atlas 自己的界面此刻看不看得见。 */
    val foreground = AppForeground()

    /** 自身操作的进程内 UI 请求(开 Atlas 的页/文件);任务服务发,MainActivity 处理。 */
    val selfUi = com.gokularun.atlas.self.SelfUi()

    /** 更新镜像:用户可增删改排序;检查更新和下载都按它走,官方 GitHub 始终兜底。 */
    val updateMirrors: com.gokularun.atlas.about.UpdateMirrorStore by lazy {
        com.gokularun.atlas.about.UpdateMirrorStore(java.io.File(filesDir, com.gokularun.atlas.about.UpdateMirrorStore.FILE))
    }

    /** 检查更新:查到的新版本跟进程走,侧栏、设置首页、关于页的红点看同一份。 */
    val updates: com.gokularun.atlas.about.UpdateChecker by lazy {
        com.gokularun.atlas.about.UpdateChecker(java.io.File(filesDir, "update-v1.json"), BuildConfig.VERSION_NAME,
            mirrorSettings = updateMirrors::snapshot,
            deviceAbis = android.os.Build.SUPPORTED_ABIS.toList())
    }

    internal val apkUpdater by lazy {
        com.gokularun.atlas.about.ApkUpdater(this, mirrorSettings = updateMirrors::snapshot)
    }
    internal val automaticUpdates by lazy { com.gokularun.atlas.about.AutomaticUpdates(this, apkUpdater) }

    /** 浮在别的 App 上的悬浮胶囊。 */
    val capsule: CapsuleController by lazy { CapsuleController(this, taskState, foreground, resources.takeoverQueue) }

    /** Atlas 自己的朗读播放器:全进程一个,聊天里的「朗读」和设置页的测试共用。 */
    val voicePlayer by lazy { com.gokularun.atlas.voice.VoicePlayer(this) }
    override val voiceSettings by lazy {
        com.gokularun.atlas.settings.VoiceSettings(getSharedPreferences(FeatureFlags.PREFS, MODE_PRIVATE))
    }

    /** 播放工作区里的一段音频(生成结果);读不到时什么都不做。 */
    private suspend fun playWorkspaceAudio(conversationId: String, path: String) {
        val prefix = com.gokularun.atlas.core.workspace.SandboxPaths.WORKSPACE + "/"
        if (!path.startsWith(prefix)) return
        val rel = path.removePrefix(prefix)
        if (rel.isEmpty() || rel.split('/').any { it.isEmpty() || it == "." || it == ".." }) return
        val dirs = com.gokularun.atlas.cap.sandbox.SandboxDirs(this)
        val key = workspaceResolver.resolve(conversationId)
        val bytes = dirs.tree.shared {
            dirs.gate.openRead(dirs.workspace(key), rel).use { g ->
                if (g.size > 20L * 1024 * 1024) null else g.read(0, g.size.toInt())
            }
        } ?: return
        val mime = android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(path.substringAfterLast('.', "").lowercase())
            ?.takeIf { it.startsWith("audio/") } ?: "audio/wav"
        voicePlayer.play(bytes, mime)
    }

    /** 合成一句话并在本机播放;关闭或未配置时跳过,失败交给聊天页显示。 */
    internal suspend fun speak(
        text: String,
        synthesize: suspend (String) -> Unit = { words ->
            val voiceModels = com.gokularun.atlas.voice.model.VoiceModelEnvironment.get(this)
            if (voiceModels.tts.migrated) {
                com.gokularun.atlas.media.readAloudMigrated(
                    words,
                    voiceSettings,
                    this,
                    voiceModels.tts,
                    play = { model, requests, streaming -> voicePlayer.playRequests(model, requests, streaming) },
                )
            } else {
                com.gokularun.atlas.media.readAloud(
                    words,
                    voiceSettings,
                    model = { choice, caps -> ProviderStore.get(this).ttsModel(choice, caps) },
                    play = { model, requests, streaming -> voicePlayer.playRequests(model, requests, streaming) },
                )
            }
        },
    ) = synthesize(text)

    /**
     * 在系统播放器里打开工作区的一段视频:经关口复制到缓存中转区再交出去,工作区本身不开放。
     * 中转区只留最近一次的副本(换一段播放时删掉上一段),其余的启动时清掉。
     */
    private suspend fun playWorkspaceVideo(conversationId: String, path: String) {
        val dirs = com.gokularun.atlas.cap.sandbox.SandboxDirs(this)
        val root = java.io.File(cacheDir, VIDEO_PLAY_DIR)
        val staging = com.gokularun.atlas.cap.web.UploadStaging(
            root,
            dirs.gate,
            maxFileBytes = com.gokularun.atlas.media.AndroidVideoPort.MAX_BYTES,
            maxTotalBytes = com.gokularun.atlas.media.AndroidVideoPort.MAX_BYTES,
        )
        val staged = dirs.tree.shared {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                root.listFiles()?.forEach { it.deleteRecursively() }
                staging.stage(dirs.workspace(workspaceResolver.resolve(conversationId)), listOf(path))
            }
        }
        val file = (staged as? com.gokularun.atlas.cap.web.UploadStaging.Result.Ok)?.staged?.files?.firstOrNull() ?: return
        val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.videoplay", file)
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW)
            .setDataAndType(uri, "video/*")
            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(intent) }
    }

    /** 取工作区一段视频的首帧当聊天卡片封面(直接在闸门句柄上解码,不复制视频);读不出来返回 null。 */
    private suspend fun videoPoster(conversationId: String, path: String): android.graphics.Bitmap? =
        com.gokularun.atlas.media.AndroidVideoPort(this, conversationId).poster(path, maxSide = 320)

    /** 人工示范。onCreate 里建好；在那之前的无障碍事件不采集。 */
    lateinit var teach: TeachRuntime
        private set
    val teachReady: Boolean get() = ::teach.isInitialized

    /** 对话页的状态跟进程走:界面关了再打开,正在跑的任务的步骤还在。 */
    val chat: ChatViewModel by lazy {
        val app = this
        ChatViewModel(
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            taskState.state,
            taskState.takeoverStage,
            object : TaskActions {
                override fun start(goal: String, conversationId: String) = TaskService.start(app, goal, conversationId)
                override fun steer(conversationId: String, messageId: String, text: String) = TaskService.start(app, text, conversationId, messageId)
                override fun enqueueFollowUp(conversationId: String, messageId: String, text: String, startIfIdle: Boolean) =
                    TaskService.enqueueFollowUp(app, conversationId, messageId, text, startIfIdle = startIfIdle)
                override fun cancelFollowUp(conversationId: String, messageId: String): Boolean =
                    app.followUpQueue.cancel(messageId) != null
                override fun drainFollowUps(conversationId: String) = TaskService.drainFollowUps(app, conversationId)
                override fun withdrawSteer(conversationId: String, messageId: String) = taskState.run(conversationId)?.withdrawSteer(messageId) ?: false
                override fun cancel() = TaskService.cancel(app)
                override fun resume() = TaskService.resume(app)
                override fun takeOver() = TaskService.takeOver(app)
                override fun handBack() = TaskService.handBack(app)
                override fun finishedMyself() = TaskService.finishedMyself(app)
                override fun skip() = TaskService.skip(app)
                override fun answer(text: String) = TaskService.answer(app, text)
                override fun approve(key: Int) = TaskService.approve(app, key)
                override fun decline(key: Int) = TaskService.decline(app, key)
                override fun show(conversationId: String) = taskState.show(conversationId)

                // 按下那一刻就换成该对话任务的编号:之后切了对话、或那个任务换了,动作也不会落到别的任务上
                private fun key(conversationId: String) = taskState.run(conversationId)?.key
                override fun cancelIn(conversationId: String) { key(conversationId)?.let { TaskService.cancel(app, it) } }
                override fun resumeIn(conversationId: String) { key(conversationId)?.let { TaskService.resume(app, it) } }
                override fun takeOverIn(conversationId: String) { key(conversationId)?.let { TaskService.takeOver(app, runKey = it) } }
                override fun handBackIn(conversationId: String) { key(conversationId)?.let { TaskService.handBack(app, runKey = it) } }
                override fun finishedMyselfIn(conversationId: String) { key(conversationId)?.let { TaskService.finishedMyself(app, runKey = it) } }
                override fun skipIn(conversationId: String) { key(conversationId)?.let { TaskService.skip(app, runKey = it) } }
                override fun answerIn(conversationId: String, text: String) { key(conversationId)?.let { TaskService.answer(app, text, it) } }
                override fun approveIn(conversationId: String, key: Int) { key(conversationId)?.let { TaskService.approve(app, key, it) } }
                override fun declineIn(conversationId: String, key: Int) { key(conversationId)?.let { TaskService.decline(app, key, it) } }
                override fun togglePipSoundIn(conversationId: String) { taskState.run(conversationId)?.togglePipSound() }
            },
            conversations,
            mainModels = com.gokularun.atlas.chat.ui.ProviderMainModelCatalog(providers),
            // 通话里在等主人回话时,这个对话里的下一句就是回话
            ownerAnswer = { id, text -> ownerQuestions.answerIn(id, text) },
            followUps = followUpQueue.changes,
            appLabel = { ConfirmationNotifier.appLabel(app, it) },
            // 虚拟屏上打开过 App,或在用内置浏览器:画中画才有画面可看(只建了空屏的不算)
            screenOpen = tasks.previewOpen
                .stateIn(scope, SharingStarted.Eagerly, tasks.agentAppShown.value || tasks.webScreenOpen.value),
            endedRunId = taskState.endedRunId,
            // 按对话取它自己的任务,不用服务对外那一份(并行时那是显示中的别的任务)
            liveRunId = { taskState.run(it)?.runId?.value },
            endedRunIds = taskState.endedRunIds,
            shownTask = taskState.shownTask,
            activeConversations = taskState.activeConversations,
            // 给人看的那句(见 TaskRun.shownGoal):数据来源的 Run 显示它的名字,条件检查显示条件原文,别的显示 goal
            runGoal = { taskState.run(it)?.shownGoal },
            runState = { taskState.run(it)?.state },
            runStage = { taskState.run(it)?.takeoverStage },
            runNotes = memory.notes,
            learning = AppLearningActions(app, memory),
            memoryItems = memory.items(),
            // 附件进对话的工作区,不需要运行环境已准备好:设备支持就给附件按钮
            sandboxReady = SandboxState.get(app).status.map { it !is SandboxStatus.Unsupported }
                .stateIn(scope, SharingStarted.Eagerly, SandboxState.get(app).status.value !is SandboxStatus.Unsupported),
            sharedFiles = taskState.sharedFiles,
            generatedAudios = taskState.audios,
            generatedVideos = taskState.videos,
            generatedMiniApps = taskState.miniapps,
            playAudio = { id, path -> playWorkspaceAudio(id, path) },
            generatedPhotos = taskState.photos,
            playVideo = { id, path -> playWorkspaceVideo(id, path) },
            videoPosterLoader = { id, path -> videoPoster(id, path) },
            activities = taskState.activities,
            steers = taskState.steers,
            summarizing = taskState.summarizing,
            importAttachments = { id, uris ->
                val sandbox = AndroidSandbox(app, SandboxState.get(app))
                val dirs = SandboxDirs(app)
                val key = workspaceResolver.resolve(id)
                val flags = FeatureFlags.get(app)
                Attachments.importInto(app, uris.map(Uri::parse), dirs.workspace(key), dirs.gate, dirs.tree,
                    freeBytes = sandbox::freeBytes, workspaceBytes = { sandbox.workspaceBytes(key) },
                    limits = AttachmentLimits(flags.attachmentMaxBytes(), flags.workspaceMaxBytes()))
            },
            describeAttachments = { uris -> AttachFiles.describe(app, uris) },
            deletionImpact = conversationDeleter::impact,
            removeConversation = { id -> followUpQueue.dropConversation(id); conversationDeleter.delete(id) },
            keptPage = pageKeeper.page,
            closeKept = { pageKeeper.close(com.gokularun.atlas.core.cap.web.KeptPageClose.User) },
            branchWorkspace = AndroidBranchWorkspace(app),
            // 标题后面加当前界面语言的「分支」后缀;源标题太长时先截短,后缀留着
            branchTitle = { base -> ChatCopy.branchTitle(base, tr(R.string.chat_branch_title_suffix)) },
            sharedDrafts = sharedDrafts,
            sharedDraftUri = { attachment ->
                sharedDrafts.attachmentFile(attachment.fileName)?.let { file ->
                    androidx.core.content.FileProvider.getUriForFile(
                        app, com.gokularun.atlas.chat.AttachFilesProvider.authority(app.packageName), file, attachment.name,
                    ).toString()
                }.orEmpty()
            },
            paused = com.gokularun.atlas.settings.AtlasPause.get(app)::paused,
            onPausedBlocked = {
                android.widget.Toast.makeText(app, tr(R.string.pause_blocked_task), android.widget.Toast.LENGTH_LONG).show()
            },
            teaching = { teach.blocksTasks() },
            onTeachingBlocked = {
                android.widget.Toast.makeText(app, tr(R.string.teach_blocked_task), android.widget.Toast.LENGTH_LONG).show()
            },
            voiceReady = voiceSettings.state.map { it.enabled && it.choice != null }
                .stateIn(scope, SharingStarted.Eagerly, voiceSettings.state.value.enabled && voiceSettings.state.value.choice != null),
            autoRead = voiceSettings.state.map { it.enabled && it.autoRead }
                .stateIn(scope, SharingStarted.Eagerly, voiceSettings.state.value.let { it.enabled && it.autoRead }),
            voicePlayback = voicePlayer.state,
            speakText = { text -> speak(text) },
            stopVoice = { voicePlayer.stop() },
            voiceFailed = voicePlayer::fail,
            projectStore = projects,
            projectDeletionImpact = projectDeleter::impact,
            removeProject = { pid ->
                projectDeleter.memberConversationIds(pid).forEach(followUpQueue::dropConversation)
                projectDeleter.delete(pid)
            },
            workspaceResolver = workspaceResolver,
            // 聊天走前台:和通话共用这条会话的前台与账本;没配思考模型时为 null,发出去会引导去设置
            desk = com.gokularun.atlas.chat.ui.DeskChatDeps(
                desk = { id -> desks.desk(id) },
                executor = { id, words -> desks.executor(id, words) },
                brain = { id, mainOverride ->
                    com.gokularun.atlas.frontdesk.deskModel(app,
                        com.gokularun.atlas.core.model.ModelSession.of(id), mainOverride,
                        conversations.runReasoningEffort(id))?.let { model ->
                        com.gokularun.atlas.core.frontdesk.LlmBrain(
                            model,
                            com.gokularun.atlas.core.frontdesk.DeskPrompt.user(
                                spoken = false, persona = com.gokularun.atlas.frontdesk.deskPersona(app),
                            ),
                            com.gokularun.atlas.core.frontdesk.DeskTools.specs(com.gokularun.atlas.core.frontdesk.DeskToolSet.User)
                                .map(com.gokularun.atlas.core.frontdesk.LlmBrain::toolSpec),
                            background = desks.background(id),
                            log = { Log.w("AtlasDesk", it) },
                        )
                    }
                },
                // 前台接的新对话不经任务那边起标题,这里按第一句话起一次;轻量模型在前,主模型兜底,用量记在这条对话上
                title = { id, first ->
                    kotlinx.coroutines.withContext(conversations.meter(id)) {
                        com.gokularun.atlas.chat.ConversationTitler.ensure(conversations, id, first, {
                            val session = com.gokularun.atlas.core.model.ModelSession.of(id)
                            val models = tasks.modelSnapshot(session = session, context = this@AtlasApp,
                                mainOverride = conversations.settings(id).main)
                            listOfNotNull(models.light, models.main)
                        }, language = AppLanguage.resolved(this@AtlasApp).tag)
                    }
                },
            ),
        )
    }

    /**
     * 系统内存紧张时释放本机识别模型(几百 MB),下次用到再加载。界面刚退到后台(UI_HIDDEN)不算紧张:
     * 悬浮胶囊里的语音输入还在用。
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && level != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            OnDeviceEngines.shared.release()
        }
    }

    override fun onCreate() {
        super.onCreate()
        // One-time legacy voice migration before any migrated consumer is initialized; a failure retains legacy behavior.
        runCatching { migrateLegacyVoice() }
        // 上次进程在复制或绑定分享草稿途中退出时留下的临时文件;目录至多保留一份有效草稿。
        runCatching { sharedDrafts.cleanup() }
        scope.launch(Dispatchers.IO) {
            runCatching { updateMirrors.ensureLoaded() }
            runCatching { com.gokularun.atlas.task.AndroidDeviceFiles.cleanupStaging(SandboxDirs(this@AtlasApp)) }
                .onFailure { Log.w("AtlasImport", "Could not clean device import staging", it) }
            // 离线语音包:上次没下完的 staging、旧版本、清单里已没有的包
            runCatching {
                // 和语音目录用同一份存放和清单(见 VoiceModelEnvironment)
                val voice = com.gokularun.atlas.voice.model.VoiceModelEnvironment.get(this@AtlasApp)
                val packs = voice.voicePacks
                if (packs != null) {
                    val catalog = voice.voicePackCatalog!!()
                    packs.cleanup(catalog)
                    // 上次在提交和写进语音目录之间被杀:文件装着、目录里没有模型,补上
                    com.gokularun.atlas.voice.ondevice.VoicePackInstaller.restoreInstalled(catalog, packs, voice.catalog)
                }
            }.onFailure { Log.w("AtlasVoice", "Could not clean voice packs", it) }
        }
        // 界面以外的文字(通知、服务、悬浮胶囊)按 App 语言取
        AppLanguage.applyDefaultLocale(this)
        UiText.source = ResourceTexts { AppLanguage.resources(this) }
        teach = TeachRuntime(this, taskState)
        teach.recover()
        registerActivityLifecycleCallbacks(foreground)
        val flags = FeatureFlags.get(this)
        // 用户点了「完全退出」:进程可能被无障碍服务重新拉起。胶囊照样接线(开关按退出算关着,见 CapsuleController),
        // 但运行环境准备和没结束的运行的善后先不做,免得刚退出就冒出一条通知;用户下次打开 Atlas 时补上(见 [resumeAfterQuit])。
        val quit = flags.quitRequested()
        // 设置 › 网络代理:Atlas 自己的连接从第一个请求起就按它走;SOCKS 代理的账号密码经全进程的认证器给
        com.gokularun.atlas.settings.NetProxyStore.get(this)
        com.gokularun.atlas.core.net.NetProxy.shared.installSocksAuth()
        // 内置浏览器:设了代理才给 WebView 设上(读设置要解密,放到后台;没设代理不为此加载 WebView)
        scope.launch(Dispatchers.IO) { runCatching { com.gokularun.atlas.cap.web.WebProxy.apply(this@AtlasApp) } }
        capsule.start()
        // 内置助手的真实现,并开始看着助手(Atlas 进程起来后,还活着的助手会自己交接 Binder)
        phone.shellManager.start()
        // 连接一可用就补上默认打开的几项能力
        phone.recovery.start()
        // 告诉内置助手:Atlas 被杀后要不要把它拉起来(胶囊一直显示或有任务在跑时才要;退出期间都不要)
        com.gokularun.atlas.cap.phone.setup.RestoreWishSync(
            phone.hub, flags.capsuleModeChanges(), taskState.busy, phone.recoverySettings.consent,
            phone.recovery.accessibility,
            // 完全退出或暂停了 Atlas:都不让助手把 Atlas 拉起来
            kotlinx.coroutines.flow.combine(flags.quitChanges(), com.gokularun.atlas.settings.AtlasPause.get(this).state) { q, p -> q || p },
        ).start()
        // 上次异常退出时留下的改动(App 被静音)在这里恢复
        scope.launch { taskRecovery.recover() }
        // 上次进程被杀时没结束的运行:现在就标为中断并告知,不等任务服务起来
        if (!quit) runRecovery.recover().let { if (it.isNotEmpty()) Log.w("AtlasTask", "${it.size} runs interrupted by process restart") }
        // 用户已绑定并打开微信渠道时恢复监听；完全退出期间由各运行入口统一拒绝补起
        wechat.ensureRunning()
        if (flags.proactive()) proactive.start(paused = quit)
        // 小应用的通知数据来源开着时启用监听、请系统绑上(不看主动能力);退出期间不绑,重新打开时再对一遍
        if (!quit) scope.launch(Dispatchers.IO) { com.gokularun.atlas.miniapp.NoticeFeedListener.sync(this@AtlasApp) }
        // 先对一下设备时区;退出期间不排闹钟,重新打开时再补排
        if (!quit) scope.launch(Dispatchers.IO) { runCatching { TriggerRuntime.syncTimeZone(this@AtlasApp); TriggerRuntime.rearm(this@AtlasApp) } }
        // 自动归档:太久没新消息的对话收进归档(设置里开着才跑);退出期间等下次打开再补
        if (!quit) autoArchiveNow()
        // 给电脑跑的「经 USB 连接」脚本;顺带清掉上次开机留下的 USB 连接信息
        scope.launch(Dispatchers.IO) { runCatching { mcp.writeUsbScript() }.onFailure { Log.w("AtlasMcp", "cannot write USB script", it) } }
        // 上次导出写到一半被杀留下的空壳条目
        scope.launch { runCatching { ShareExporter(this@AtlasApp).cleanPending() } }
        // 上次存音乐库写到一半被杀留下的空壳条目
        scope.launch { runCatching { com.gokularun.atlas.cap.audio.AudioExporter(this@AtlasApp).cleanPending() } }
        scope.launch { runCatching { com.gokularun.atlas.media.AudioShareExporter(this@AtlasApp).cleanPending() } }
        // 上次存相册写到一半被杀留下的空壳条目
        scope.launch { runCatching { com.gokularun.atlas.cap.image.ImageExporter(this@AtlasApp).cleanPending() } }
        // 上次分享图片、视频复制到一半被杀留下的空壳条目
        scope.launch { runCatching { com.gokularun.atlas.media.ShareFileExporter(this@AtlasApp).cleanPending() } }
        // 上次存影片库写到一半被杀留下的空壳条目
        scope.launch { runCatching { com.gokularun.atlas.media.VideoExporter(this@AtlasApp).cleanPending() } }
        // 上次进程留下的网页上传副本
        scope.launch { runCatching { WebFiles.clearStale(this@AtlasApp, SandboxDirs(this@AtlasApp).gate) } }
        // 上次进程留下的视频播放副本
        scope.launch(Dispatchers.IO) { runCatching { java.io.File(cacheDir, VIDEO_PLAY_DIR).deleteRecursively() } }
        // 上次进程下载到一半的生成视频
        scope.launch(Dispatchers.IO) { runCatching { java.io.File(cacheDir, com.gokularun.atlas.media.AndroidVideoGenerationPort.CACHE_DIR).deleteRecursively() } }
        // 上次通话中进程被杀留下的录音临时文件(两路原始音频未加密)
        scope.launch(Dispatchers.IO) { runCatching { com.gokularun.atlas.calls.CallRecordings.cleanupTemp(java.io.File(filesDir, "call-recordings")) } }
        // 更新已经装上后,关于页下好的安装包
        scope.launch(Dispatchers.IO) { runCatching { apkUpdater.dropInstalled() } }
        // 运行环境没准备好(首次启动、Atlas 升级后)就在后台准备,不联网、对用户不可见
        if (!quit) RuntimePreparer.ensure(this)
        // 导入的技能的文件跟打包的脚本一起同步进沙箱
        SkillsSync.imported = { memory.skills().importedFiles() }
        // 沙箱就绪(启动时已就绪,或刚装好)就把技能目录核对一次:App 更新带来的脚本马上能用
        scope.launch {
            SandboxState.get(this@AtlasApp).status.first { it is SandboxStatus.Ready }
            val state = SandboxState.get(this@AtlasApp)
            runCatching { SkillsSync.sync(SandboxDirs(this@AtlasApp)) { state.status.value is SandboxStatus.Ready } }
        }
    }

    /**
     * 按设置把太久没有新消息的对话收进归档:启动时跑一次,设置里改了天数也跑一次。
     * 正在跑任务的对话和用户此刻在看的对话不动;之后再有新的一轮写进来会自动取消归档。
     */
    fun autoArchiveNow() {
        val days = FeatureFlags.get(this).autoArchiveDays()
        if (days <= 0) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                AutoArchive.run(
                    conversations, days,
                    running = taskState.activeConversations.value,
                    currentId = (conversations.currentChat() as? CurrentChat.Open)?.id,
                    isRunning = { it in taskState.activeConversations.value },
                )
            }.onFailure { Log.w("AtlasChat", "could not auto archive conversations", it) }
        }
    }

    /** One-time legacy voice migration; builds the read-only snapshot without initializing [calls]. */
    private fun migrateLegacyVoice() {
        val environment = com.gokularun.atlas.voice.model.VoiceModelEnvironment.get(this)
        val source = com.gokularun.atlas.voice.model.LegacyVoiceSnapshotSource {
            val profileStore = com.gokularun.atlas.calls.CallVoiceProfileStore.create(this)
            val activeProfileId = com.gokularun.atlas.calls.CallSettings.create(this).state.value.activeVoiceProfileId
            com.gokularun.atlas.voice.model.LegacyVoiceSnapshot(
                speech = speech.legacySnapshot(),
                tts = voiceSettings.legacySnapshot(),
                realtime = profileStore.legacySnapshot(activeProfileId),
            )
        }
        environment.migrateLegacy(source)
    }

    /** 用户重新打开 Atlas:补上退出时略过的启动工作(见 [com.gokularun.atlas.AtlasQuit])。 */
    fun resumeAfterQuit() {
        runRecovery.recover()
        RuntimePreparer.ensure(this)
        autoArchiveNow()
        mcp.ensureRunning()
        wechat.ensureRunning()
        if (FeatureFlags.get(this).proactive()) proactive.start(paused = false)
        scope.launch(Dispatchers.IO) { com.gokularun.atlas.miniapp.NoticeFeedListener.sync(this@AtlasApp) }
        scope.launch(Dispatchers.IO) {
            runCatching {
                TriggerRuntime.syncTimeZone(this@AtlasApp)
                TriggerRuntime.rearm(this@AtlasApp)
            }.onFailure { Log.w("AtlasTrigger", "could not restore schedules after quit", it) }
        }
    }
}

/** 聊天视频卡片点开时的播放副本目录(cacheDir 下);和 res/xml/video_playback_files.xml 对应。 */
private const val VIDEO_PLAY_DIR = "videoplay"
