package com.gokularun.atlas

import com.gokularun.atlas.core.action.ActionExecutor
import com.gokularun.atlas.core.action.ActionRecorder
import com.gokularun.atlas.core.action.Origin
import com.gokularun.atlas.core.action.execution
import com.gokularun.atlas.core.safety.guard.OperationGuards
import com.gokularun.atlas.core.model.Part
import com.gokularun.atlas.core.run.record.RunSink
import com.gokularun.atlas.core.tool.ToolDispatcher
import com.gokularun.atlas.core.tool.ToolExecution

/** 设备测试里直接做一个工具调用:和产品一样经执行入口(不配确认关卡,不等锁屏)。 */
suspend fun ToolDispatcher.runAction(call: Part.ToolCall): ToolExecution =
    ActionExecutor(this, OperationGuards(), null, gate = {}, recorder = ActionRecorder(RunSink.NONE)).run(call, Origin.Model(0)).execution()
