package com.meowmorize.core.model

/**
 * 布局偏好：让用户覆盖「自动判断设备形态」的结果。
 *
 * 自动判断用 `smallestScreenWidthDp >= 600`（平板），不看当前方向——
 * 一台手机横过来宽度也能到 800dp，按宽度判会被误认成平板。
 */
enum class LayoutPreference {
    AUTO,
    PHONE,
    TABLET,
    ;

    companion object {
        fun fromName(name: String?): LayoutPreference =
            entries.firstOrNull { it.name == name } ?: AUTO
    }
}

/**
 * 字体大小档位。
 *
 * 系数乘在系统 fontScale 之上，所以「系统已调大」的用户再选「大」仍会更大。
 * 上限刻意压在 1.3：再大就会把底栏标签、评分按钮这类定高组件挤出边界。
 */
enum class FontSizeOption(val scale: Float) {
    SMALL(0.9f),
    DEFAULT(1.0f),
    LARGE(1.15f),
    EXTRA_LARGE(1.3f),
    ;

    companion object {
        fun fromName(name: String?): FontSizeOption =
            entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}
