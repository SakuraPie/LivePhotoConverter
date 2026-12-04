# Live 动态照片转换器

面向 HONOR、HUAWEI、Xiaomi 相册的 Live Photo 转换 App。支持从图库一次选择一张或多张带 HUAWEI/HONOR `LIVE_` 尾标的 JPEG，并输出命名以 `_MP.jpg` 结尾的复合动态照片。

## 当前能力

- 从系统图库选择 JPEG；转换使用图库授予的 URI，定位可删除的源媒体项时会请求照片读取权限。
- 同时识别 HONOR/HUAWEI `LIVE_` 和 Google/MIUI MotionPhoto 两类输入。
- 根据设备品牌自动选择输出格式：Xiaomi/Redmi/POCO 输出 Google MotionPhoto；HONOR/HUAWEI 输出 XMP + Xiaomi Exif + `LIVE_` 尾标混合格式。
- 多文件按顺序逐张处理，每次只保留一个文件的临时数据和媒体解码资源。
- 可扫描全相册 JPEG，只读取文件头和末尾尾标进行结构筛选，不复制整张图片、不生成缩略图。
- 可扫描全相册图片的精确 SHA-256 重复项，每组保留最早加入 MediaStore 的一张，其余按每批最多 1000 张请求系统删除。
- 保留主图、HDR GainMap、MPF 关系和 MP4 原始字节。
- 重建标准 XMP Motion Photo 元数据。
- 兼容已有 XMP 的 `samples/general.JPG`，也支持只有 Exif 和 HONOR 尾标的 `samples/honortest2.jpg`。
- 在 ExifIFD 写入 Xiaomi 私有标签 `0x8897=1`。
- 保存到 `DCIM/LivePhoto`，随后回读大小和 SHA-256。
- 输出 JPG 的文件修改时间以及相册 `DATE_TAKEN`、`DATE_MODIFIED`、`DATE_ADDED` 统一使用拍摄时间；依次从 Exif、MediaStore `DATE_TAKEN`、视频创建时间获取。
- 默认在相册输出和回读校验成功后请求删除源文件，可通过界面开关关闭。
- 所有处理都在本机完成，应用不申请网络权限。

界面采用 Material 3 TopAppBar、Card、List、Button 和动态配色，保留“选择”“转换”“扫描相册”“扫描并清理相册重复项”及删除开关。扫描确认与处理过程使用全屏半透明进度层。日志区支持“复制”和“清空”。转换任务由 Activity 生命周期持有的 ViewModel 管理，屏幕旋转和深色模式切换不会重建任务状态。

为定位图库中的原始媒体项并生成系统删除确认，App 会请求照片读取权限。拒绝权限时仍可转换，但来自云相册或第三方 Gallery Provider 的文件可能无法自动删除。

## 构建

```bash
./gradlew testDebugUnitTest
./gradlew assembleDebug
./gradlew assembleRelease
```

使用项目脚本构建签名 APK：

```bash
./bin/build_release.sh
```

最低系统版本为 Android 10（API 29），输出 APK 位于 `app/build/outputs/apk/debug/` 或 `app/build/outputs/apk/release/`。

Release 签名配置从 `local.properties` 读取，keystore 和密码文件不会被 Git 跟踪。Release 构建启用 R8，资源压缩保持关闭以避免此前确认的运行时资源缺失问题。

Release APK 与调试 APK 签名不同。已经安装调试版的设备需要先卸载调试版，再安装 Release 版。

## 首版输入范围

只接受 JPEG 内部带有 HONOR/HUAWEI 60 字节尾标、MP4 起点可验证为 `ftyp` box 的文件。源图可以带 XMP/MPF/GainMap，也可以像 `samples/honortest2.jpg` 一样只有 Exif 和视频；缺少 XMP 时会自动生成。Apple paired video、OPPO/vivo 私有格式、HEIC/AVIF 不在当前支持范围内。

## 目录

- `app/`：Android App 源码与单元测试
- `samples/`：真实输入与理想输出样本
- `docs/`：Live Photo 格式和开发说明
- `tools/`：Python 参考转换工具
- `release/`：签名 APK、R8 mapping 和发布说明
- `bin/`：Release 构建与崩溃日志脚本

关键实现位于：

- `core/LivePhotoConverter.kt`：分析与拼装主流程
- `jpeg/XmpRewriter.kt`：Motion Photo XMP 重建
- `jpeg/ExifRewriter.kt`：小米 Exif 标记写入
- `jpeg/MpfParser.kt`：GainMap/MPF 校验与偏移修正
- `ui/ConversionViewModel.kt`：转换、相册保存、回读和删除状态机
- `ui/ConverterScreen.kt`：Compose 界面
- `storage/GalleryScanner.kt`：全相册动态照片轻量扫描
- `storage/DuplicatePhotoScanner.kt`：全相册精确重复照片扫描
