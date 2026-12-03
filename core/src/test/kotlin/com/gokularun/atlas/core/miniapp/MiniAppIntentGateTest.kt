package com.gokularun.atlas.core.miniapp

import com.gokularun.atlas.core.agent.AgentLoop
import com.gokularun.atlas.core.agent.FakeModel
import com.gokularun.atlas.core.agent.TaskState
import com.gokularun.atlas.core.assembly.toolDispatcher
import com.gokularun.atlas.core.miniapp.MiniAppSamples.LEDGER_HTML
import com.gokularun.atlas.core.miniapp.MiniAppSamples.LEDGER_JSON
import com.gokularun.atlas.core.model.ModelReply
import com.gokularun.atlas.core.model.Part
import com.gokularun.atlas.core.model.Role
import com.gokularun.atlas.core.model.StopReason
import com.gokularun.atlas.core.run.RunId
import com.gokularun.atlas.core.run.RunOrigin
import com.gokularun.atlas.core.run.RunProvenance
import com.gokularun.atlas.core.run.RunSpec
import com.gokularun.atlas.core.screen.vision.LocScreen
import com.gokularun.atlas.core.testing.answerReply
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneOffset

/**
 * 用户在场时第一个「要动手」的调用前有意图判断，判成讨论就只许直接回答（AgentLoop）。
 * 小应用是用户自己的本机数据：查、记、撤销和查记忆、存记忆一样不经过这一道，不然「午饭花了 32 块」被判成讨论，
 * 模型只回「我来记」、什么都没写，任务还算办成了（真机验收 E2）。
 */
class MiniAppIntentGateTest {
    @get:Rule val tmp = TemporaryFolder()

    private val store by lazy { MiniAppStore(tmp.root.resolve("miniapps"), JdbcOpener, { 1_800_000_000_000L }) }
    private val port by lazy { LocalMiniAppPort(store, MiniAppSaver(store, { _, _ -> emptyList() }, ZoneOffset.UTC), NoHost, ZoneOffset.UTC) }

    @After fun closeAll() = store.list().forEach { store.delete(it.id) }

    private object NoHost : MiniAppHost {
        override fun paused() = false
        override fun scriptsAvailable() = false
        override suspend fun askAtlas(appId: String, goal: String) = error("not used")
        override suspend fun ai(appId: String, prompt: String) = error("not used")
        override suspend fun script(appId: String, file: File, input: String) = error("not used")
    }

    private fun call(id: String, name: String, args: String) =
        ModelReply(listOf(Part.ToolCall(id, name, args)), StopReason.ToolUse, null)

    private fun toolResult(model: FakeModel, request: Int) =
        model.requests[request].last { it.role == Role.Tool }.parts.filterIsInstance<Part.ToolResult>().single().content

    private fun run(task: String, vararg replies: ModelReply): Pair<FakeModel, TaskState> {
        val spec = RunSpec(RunId("r1"), task, "conv-1", provenance = RunProvenance(RunOrigin.Ui))
        val model = FakeModel(*replies)
        val judge = FakeModel(ModelReply(listOf(Part.Text("DISCUSS")), StopReason.EndTurn, null))
        val end = runBlocking {
            AgentLoop(model, toolDispatcher(LocScreen(), runSpec = spec, miniapps = port), "B", intentJudge = judge).run(task)
        }
        assertEquals("没有去问意图", 0, judge.requests.size)
        return model to end
    }

    private fun ledger() =
        store.create(parseManifest(LEDGER_JSON).getOrThrow(), mapOf("ui/index.html" to LEDGER_HTML.toByteArray()), AppOrigin.Own, null).id

    @Test fun recordingIntoAMiniAppIsNotStrippedAsDiscussion() {
        val id = ledger()
        val (model, end) = run("午饭花了 32 块",
            call("c1", "miniapp_run", """{"id":"$id","action":"add","params":{"amount":32,"note":"午饭"}}"""),
            answerReply("记进账本了"),
        )
        assertTrue(end.toString(), end is TaskState.Succeeded)
        val written = toolResult(model, 1)
        assertTrue(written, "\"ok\":true" in written)
        assertEquals(1, store.engine(id, ZoneOffset.UTC).counts()["entries"])
    }

    @Test fun lookingUpAndUndoingAreNotStrippedEither() {
        val id = ledger()
        val (model, _) = run("刚才那笔记错了，撤掉",
            call("c1", "miniapp_open", """{"id":"$id"}"""),
            call("c2", "miniapp_query", """{"id":"$id","sql":"SELECT _id FROM entries"}"""),
            answerReply("好"),
        )
        assertTrue(toolResult(model, 1), "\"ok\":true" in toolResult(model, 1))
        assertTrue(toolResult(model, 2), "\"ok\":true" in toolResult(model, 2))
    }
}
