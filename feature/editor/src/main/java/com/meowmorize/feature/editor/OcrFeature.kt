package com.meowmorize.feature.editor

/**
 * 拍照 / 相册取字（端侧 OCR）的开关。
 *
 * 为什么现在是关的：v1.3.1 起有用户反馈「识别时闪退」，v1.3.2 修掉了闪退之后，
 * 识别本身在高像素机型上仍然一直失败（同一台设备拍照、相册两条路径都不出字）。
 * 与其让一个能点、但点了没用的按钮留在界面上，不如先下线：
 * 「粘贴文本」这条路本来就是最稳的，且完全不依赖识别引擎。
 *
 * 重新打开需要做的事（顺序别乱）：
 * 1. 在真机上跑通「拍照 → 四点框选 → 识别」全流程，并保留 `OcrResult.detail` 的输出；
 * 2. 把这里的值改回 true；
 * 3. 恢复 README 里被标注为「暂时下线」的说明。
 *
 * 代码刻意没有删除：`MlKitOcrRepository`、`QuadCropDialog` 和编辑器里的接线都还在，
 * 只是入口不显示。这样重开是一次开关，而不是一次重写。
 */
internal const val OCR_ENABLED: Boolean = false
