package com.gokularun.atlas.task

import com.gokularun.atlas.R
import com.gokularun.atlas.core.agent.FailureCode
import com.gokularun.atlas.core.agent.TaskState
import com.gokularun.atlas.i18n.tr

/** Translate structured failures before publishing or saving the result. */
internal fun localizeTaskFailure(state: TaskState): TaskState {
    if (state !is TaskState.Failed) return state
    val reason = when (state.code) {
        FailureCode.ModelRateLimited -> tr(R.string.task_model_rate_limited)
        null -> return state
    }
    return state.copy(reason = reason)
}
