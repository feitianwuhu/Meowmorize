package com.meowmorize.core.designsystem.window

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalConfiguration
import com.meowmorize.core.model.LayoutPreference

/**
 * 当前设备该用哪一套骨架。
 *
 * 三档而不是「手机 / 平板」两档：手机竖屏、手机横屏、平板，
 * 后两者的共同点是**宽度够放两栏**，但竖屏手机上放两栏会把内容压扁。
 */
@Immutable
enum class DeviceLayout {
    PHONE_PORTRAIT,
    PHONE_LANDSCAPE,
    TABLET,
    ;

    /**
     * 是否该把「上下堆叠」改成「左右分栏」。
     *
     * 注意：这不是「是不是平板」的同义词——手机横屏同样要分栏，
     * 因为横向空间够、纵向反而紧（键盘 / 手势条都占地方）。
     */
    val isWide: Boolean get() = this != PHONE_PORTRAIT
}

/** 平板的最小宽度门槛（dp）。Android 官方对 sw600dp 的约定。 */
const val TABLET_MIN_WIDTH_DP = 600

/**
 * 由窗口尺寸与用户偏好算出布局。
 *
 * 判平板看 `smallestScreenWidthDp` 而不是当前宽度：一台 1080p 手机横过来
 * 宽度能到 800dp，按当前宽度判会被误认成平板，于是手机横屏就被「平板化」了。
 * smallestWidth 是设备固有的短边，横竖屏都不变，这才是形态的可靠判据。
 */
fun resolveDeviceLayout(
    smallestWidthDp: Int,
    screenWidthDp: Int,
    screenHeightDp: Int,
    preference: LayoutPreference,
): DeviceLayout = when (preference) {
    LayoutPreference.TABLET -> DeviceLayout.TABLET
    LayoutPreference.PHONE ->
        if (screenWidthDp > screenHeightDp) DeviceLayout.PHONE_LANDSCAPE else DeviceLayout.PHONE_PORTRAIT
    LayoutPreference.AUTO -> when {
        smallestWidthDp >= TABLET_MIN_WIDTH_DP -> DeviceLayout.TABLET
        screenWidthDp > screenHeightDp -> DeviceLayout.PHONE_LANDSCAPE
        else -> DeviceLayout.PHONE_PORTRAIT
    }
}

/** 供界面层读取的布局；默认竖屏手机（预览 / 测试环境下的保守值）。 */
val LocalDeviceLayout = staticCompositionLocalOf { DeviceLayout.PHONE_PORTRAIT }

/**
 * 跟随窗口变化重新解析布局。
 *
 * 旋转、分屏、折叠屏展开都会改 Configuration，这里必须重算——
 * 只在启动时算一次的话，横过来仍然是一栏。
 */
@Composable
fun rememberDeviceLayout(preference: LayoutPreference): DeviceLayout {
    val configuration = LocalConfiguration.current
    val smallestWidth = configuration.smallestScreenWidthDp
    val width = configuration.screenWidthDp
    val height = configuration.screenHeightDp
    return remember(preference, smallestWidth, width, height) {
        resolveDeviceLayout(smallestWidth, width, height, preference)
    }
}
