package com.gokularun.atlas.core.cap.transcribe

import com.gokularun.atlas.core.tool.AgentTool

internal object TranscribeGroup {
    val tools: List<AgentTool> = listOf(AudioTranscribe)
}
