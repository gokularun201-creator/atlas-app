package com.gokularun.atlas.core.miniapp

/**
 * 随 APK 带的小应用组件库（设计稿 §8.2）的契约：版本号对应 `https://lib.atlas.local/<版本>/` 下的 atlas-ui.js、atlas-ui.css，
 * [TAGS] 是这一版定义的全部自定义元素。小应用界面只该用这些标签；内置技能 miniapp-authoring 的例子按它检查。
 */
object ComponentLib {
    const val VERSION = 1

    val TAGS: Set<String> = setOf(
        "atlas-list",
        "atlas-form",
        "atlas-stat",
        "atlas-chart",
        "atlas-checklist",
        "atlas-calendar",
        "atlas-empty",
        "atlas-ask",
        "atlas-run",
        "atlas-source-badge",
    )
}
