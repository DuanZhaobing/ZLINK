# ZLink 0.11.0 云端接续说明

目标是让 Nikon Z50II 用户在 Android 10 及以上手机和 iPhone 13 及以上机型上，离线浏览、选择并导入 JPEG 和 NEF 原图。请用中文沟通。当前版本的实现细节、启动方式和测试见 README.md。

## 每版发布与 Google Drive 交付

自 0.11.0 起，每个安卓发布版本均需将两个文件分别上传到用户 Google Drive 根目录，保持私有。

1. 运行自动化测试，记录模拟测试和真机验证范围。检查 APK 的包名、版本号、签名和文件内容。
2. 上传 `ZLink-v<版本号>-preview.apk`，供手机直接安装。另上传通过恢复校验的 `ZLink-v<版本号>-Git-backup.zip`，沿用下文的历史口令清理规则。勿上传整个 build 目录、测试工具 APK、签名私钥、密码或个人照片。
3. 上传前检查同名文件。内容一致时复用，内容不同先核查版本，避免覆盖。上传后核对两个文件的大小、SHA-256 和共享状态，分别提供下载链接。

0.11.0 的两份文件已分别上传并核对，均未共享。发布标签与备份仍对应 a0a9ef0。

## 0.11.0 当前进度

- 从本地 3b799c9 继续。按用户要求，优先完善 Android，iOS 工程保留在 0.10.0。本版未运行新的 Xcode 检查，没有苹果签名或 TestFlight 邀请。请勿申请付费服务或上传凭证。
- 21c571d 实现全屏预览和「保存这张」。双击切换放大与还原，双指缩放和单指拖动。Camera.Preview 独占一份临时原图，直接保存时交给相册写入线程，关闭、取消、退出预览和正常失败路径会清理。预览不会占用或替换未完成的手动批次。强制杀进程可能留下系统缓存。
- 6c9084b 增加选片总大小和两条进度。多张手动批次的整批进度由完成或跳过的项目大小与当前文件位置计算，重试时不累加已接收的数据。恢复批次从剩余项目开始计算。全部接收后仍要检查协议和相册写入状态。
- Android 独立测试包 `build/ZLink-v0.11.0-preview.apk` 的包名为 dev.zlink.preview，版本码 11，最低 API 29，目标 API 34。验签通过，与本工作区 0.10.0 预览包的证书一致。SHA-256 为 `6bd1ea96ede834a88e130966eae4d6467b7d2a9b1992cd939cee46648cf8cdbc`。仅声明联网和读取网络状态权限。请只交付预览 APK，私钥、密码、模拟器和测试 APK 不随包分发。
- 基线 73 项，Linux 完整回归 78 项全部通过，零跳过。新增 Java 回环测试覆盖单次预览下载、分块断线恢复、取消和截断、错误响应清理，以及大批次进度。分块测试使用模拟 RAW 字节，未验证真实 NEF 解码。
- Android 模拟器使用独立的 tests/android/ 测试程序。运行方式见 README。云端 Linux 没有 KVM，Android 10 软件模拟器能识别旧包版本码 10，但系统设置和桌面发生渲染崩溃，系统服务重启，覆盖安装命令超时。未完成新版启动、手势和 MediaStore 校验。建议在支持硬件加速的空白模拟器上复测。测试仅面向全新、无私人数据的虚拟设备，不要安装测试程序到手机。
- 未连接实体 Z50II 或手机。下一步先验证真实热点和机身会话，再测试单张 JPEG 预览直接保存、缩放、NEF 兼容性、大批次暂停和恢复。实际速度、双 Wi-Fi 路由及厂商系统行为需要实测。尚无 BLE 唤醒和锁屏传图。
- 延续历史备份规则。独立恢复包去除 0.3.0 固定测试口令，另附原仓库用增量包。私有 GitHub 仓库采用独立历史，只同步校验后的文件树。不可直接推送本地 main 或标签。

## 0.10.0 历史进度

- 从 4d2d6c4 接续。Android、SwiftUI 连接页和选片操作已更新。两端均提供 JPEG、NEF 和全部格式，选择跨筛选保留。Android 在本页匹配项上全选，iPhone 对已加载的匹配项全选。保存时留意其他页和筛选外选择。iOS 增加仅添加照片的权限状态及系统设置入口。
- Java、C++ 和 Python 在 OpenSession 首先使用事务号 0，仅收到 0x2004 时再试旧事务号 1。分别处理命令通道和事件通道的 InitFail、会话占用和握手保活。拒绝建立会话时不向机身发送 CloseSession。实际 Z50II 响应类型仍需验证。
- 新增 ios/install_device.py。默认只检查工具链和普通 Debug 目标。仅在用户 Mac 本地执行 --install 时由 Xcode 使用本地账户自动签名，校验应用标识、团队和平台后调用 devicectl。4 项工具测试使用模拟命令，未实际签名或安装到手机。操作步骤见 README.md。请勿上传 build/iPhone/、签名私钥、个人照片或设备标识。
- 独立 Android 预览包 dev.zlink.preview 的版本码为 10，与本工作区 0.9.0 预览包签名证书一致。build/ZLink-v0.10.0-preview.apk 的 SHA-256 为 e328ddc79bab88adc4b92857cc2d6558dae67b8644249008d4175f5a80e35433。尚未在 Android 手机或安卓模拟器安装。
- V0.9.0 基线 61 项、握手兼容性阶段 67 项、V0.10.0 最终 Linux 73 项自动化测试均通过，零跳过。含 Java、Swift、C++、Python 和本机安装工具模拟测试。没有实际机身性能数据。
- [GitHub Actions 第 3 次运行](https://github.com/DuanZhaobing/ZLINK/actions/runs/52909194145)通过，受测远端提交 66c810a 对应本地 5a394da。之后只改 Android、相关测试及文档。Xcode 16.4 的工具链与 Debug 配置检查、33 项 macOS 测试、4 次无签名构建全部通过。iPhone 13 模拟器运行 iOS 26.2，验证启动、目录、缩略图和 JPEG 解码、PhotoKit 写入、重复保存跳过与格式筛选逻辑。已检查临时模拟器连接页和选片页截图。私有工作流仅在检查成功后保留这两张截图 3 天。Wi-Fi 提示及权限弹窗仍需实体设备验证。
- 真机优先验证 Z50II 的 AP 连接、相机忙碌与拒绝、首次本地网络授权、相册拒绝后从设置返回、跨筛选保存。然后核对 JPEG / NEF、批次恢复和自动传图。未实现 BLE 唤醒、专有配对或锁屏传图。
- 备份方式沿用 0.8.0。独立恢复包不含早期固定测试口令，已有原始基线者可用增量包保留原提交号。GitHub 仍使用独立历史。

## 0.9.0 历史进度

- 从本地 661da46 继续。Android 与 iOS 都提供「自动识别热点」，直连相机热点时从系统读取单一 Wi-Fi 局域网 IPv4 网关，确认后尝试 PTP/IP。自动模式核对厂商字段后才读取存储卡。地址不可用、网络变化或厂商不匹配时，保留手输连接方式。没有扫描网段、BLE 配对、Wi-Fi 唤醒或后台传图。
- 两端在追加分块前比较已有缓存首尾各最多 64 KiB，抽查失败重新接收。仅验证边界，缓存中间的数据变化仍可能漏检。Android 首次路由暂不可用时重试原目标，成功读取目录后再记住地址。
- Android 版本码 9。独立预览包 build/ZLink-v0.9.0-preview.apk 通过签名校验，包名 dev.zlink.preview，证书与本工作区的 0.8.0 相同。SHA-256 为 6129c5d6aa8b52b9eef204f177c49045b9927ef5798f51ad4599227c4ac599aa。私钥、口令、APK 和照片均不进备份或 Git。
- 基线 52 项、热点阶段 57 项、最终 Linux 完整回归 61 项全部通过，零跳过。新增 256 张 JPEG 批次在首张、中间和末张掉线的模拟测试，Java 与 C++ 各重连三次，检查请求次数和本地文件。两端均验证缓存尾部损坏后重新接收。
- [GitHub Actions 第 2 次运行](https://github.com/DuanZhaobing/ZLINK/actions/runs/52907389183)成功。受测远端提交 f950be6 对应本地 ad01458，之后只更新文档。Xcode 16.4 通过 26 项回环测试和 4 项无签名构建。iPhone 13 模拟器运行 iOS 26.2，应用启动后自动读取 3 条模拟照片记录、解码缩略图和 JPEG、用 PhotoKit 添加一张测试 JPEG，再次导入跳过。原图只下载两次，自检与实际模拟导入各一次。日志含 ZLINK_SIM_OK。无 AppIntents 依赖，Xcode 跳过该元数据提取。
- 新增 ios/check-simulator.py。GitHub Actions 使用现有手动工作流。Mac 本机运行模拟器请执行 ZLINK_RUN_SIMULATOR=true bash ios/check-mac.sh。模拟器只连接本机 127.0.0.1，使用项目已有的测试 JPEG。模拟器预先授予仅添加照片权限，没有手势、真机权限弹窗、实体 Z50II、真实热点识别或实际吞吐数据。
- 真机优先检查 iPhone 的本地网络授权与 Wi-Fi 网关可见性、Android 多 Wi-Fi 选路和实际相机厂商字段。再从单张 JPEG 验证相册写入、同一照片去重，随后测试 NEF、跨重启继续批次、断网重连和自动传图。普通 iPhone 真机安装需要在 Xcode 上配置 Apple 开发团队和签名。
- 沿用 0.8.0 的备份方式，云盘独立副本移除早期构建脚本固定测试口令，原始基线仓库可按 RESTORE.txt 使用增量包保留原提交标识。不要将本地标签直接推往 GitHub。

## 0.8.0 历史进度

- 本地从 75fb356 接续。两端均记录最近一批手动传图，按原顺序继续保存。Android 可暂停，iOS 沿用「停止」。重连原相机、关闭自动传图，点「继续上次」。恢复前先核对全部待传照片。机身、句柄或元数据不符会保留记录并停止。清除或替换批次均需确认。自动传图、预览、自检不替换手动批次。
- Android 的 SharedPreferences 和 iOS 的 UserDefaults 只为批次保存文件句柄、机身与照片元数据的 SHA-256 摘要及进度。序列号为空白或含问号时，禁用跨连接恢复和已有会话的自动重连。摘要无法识别所有元数据完全相同的替换文件。相册写入与进度落盘也不是原子操作，仍需实机验证强制退出时的去重行为。
- Linux 的 bash tests/check-linux.sh 通过 52 项模拟测试，零跳过。Java 客户端分两次启动，模拟三张已完成一张后只下载余下两张，另测换机、文件丢失或变化、核对中暂停和记录损坏。Swift 以隔离的 UserDefaults 验证顺序、进度、拒绝恢复及清理，C++ 和 Java 回环覆盖异常序列号。SwiftUI 仅做普通和 Hotspot 条件语法检查。
- Android 版本码 8，独立预览包 dev.zlink.preview 已验签，与本工作区的 0.7.0 预览包证书一致。构建产物 build/ZLink-v0.8.0-preview.apk 的 SHA-256 为 137027bde818d81bdf34f5a5c26b01ab10bb5b5bcbff1b48342b7768965bf73e。构建产物和签名材料不进 Git 或云盘备份。
- 本版跳过云端 Xcode 检查，后续可手动运行工作流或在 Mac 上执行 bash ios/check-mac.sh。未在手机、相机或图形模拟器上运行。真机优先验证 Z50II 热点、单张 JPEG 自检与相册保存，再用三张照片验证暂停、断线、重启、换机拒绝和继续时不重复保存。
- 0.8.0 的云盘压缩包包含独立的 ZLink.bundle 和源码快照。为移除旧版固定测试口令，独立备份只改动 0.3.0 的 build.ps1，各本地提交标识因此改变，0.4.0 起每版源码树不变。已有原始 39ae906 基线时，按 RESTORE.txt 使用 original-since-v0.3.bundle 可保留全部原始提交标识。不要把本地历史推送到 GitHub。

## 0.7.0 历史进度

- 从 ba85373 接续。Android 未连接时可在诊断里检查 Wi-Fi 网关，仅在用户确认后填入。Android 和 iPhone 新增单张 JPEG 自检，选中一张后通过诊断或菜单启动，独立临时文件隔离续传缓存，读取原图、检查长度与文件头、试解码后清理，不写入相册。报告含连接与目录时间、缩略图状态、原图大小、下载耗时、平均速度与重连次数。
- Android 版本码 7。独立预览 APK 的 SHA-256 为 0932d27b4dc366fd4754e1f23a329339259b33d6080889c39448c5fd8c7b9e80。包名和签名证书已核对，与本工作区生成的 0.6.0 预览包一致。签名文件和构建产物留在 build/，不加到 Git。
- Linux 先运行原 36 项，再运行 44 项回环测试，全部通过、零跳过。新增 Java 和 Swift 自检联调，覆盖热缓存、缩略图不可用、RAW、目录移除、信息变化、错误文件头、错序、解码失败、清理及报告脱敏。平台解码结果由测试注入，未测实体相机、移动系统解码、实际热点、相册写入或真实速度。
- 新增仅手动触发的 GitHub Actions 工作流 .github/workflows/ios-check.yml。已在私有仓库 [DuanZhaobing/ZLINK](https://github.com/DuanZhaobing/ZLINK) 启用。Linux 已做 YAML、Shell 和 Swift 语法检查及传输模块编译。[首次云端检查](https://github.com/DuanZhaobing/ZLINK/actions/runs/52840544499)已通过。macOS 上的 Xcode 16.4 完成 20 项回环测试和 4 次无签名构建，包括模拟器目标 Debug、Release、Hotspot 和 iPhone 设备 SDK Release，未运行模拟器界面。无签名产物不可直接安装。下一步优先做 Z50II 直连自检及相册保存，记录实际固件与系统版本。

## 0.6.0 历史进度

- main 基线 39ae906，标签 v0.3.0 至 v0.6.0。历次完整回环回归分别为 21、24、32、36 项，均零跳过。各版本 Google Drive 根目录备份取名 ZLink-v版本号-Git-backup.zip，解压后从 ZLink.bundle 克隆即可恢复所有历史和标签。备份仅收录 Git 跟踪的文件及历史。
- Android 版本码 6，目标 API 34，最低 API 29。Linux 已完成 Java 编译、D8 转换、打包和测试签名校验。独立预览包用 dev.zlink.preview，不使用原包签名，保留旧版时注意重复导入。重建见 README.md。私钥和口令留在本地 build/，不要上传。网络查询仍使用系统保留但已标记弃用的 getAllNetworks，需在不同安卓系统验证选网和路由。
- 本次独立 APK 的 SHA-256 为 383fc7c737f243c278d64677338696f4979d1c58e9f44be788741b060b7305ee。
- iOS 图片改为在可见时加载，内存缓存按会话管理。新增 Transfer.swift，用 Swift 6.0.3 在 Linux 上编译并跑通 C++ 模拟掉线续传和速率采样。两种 Swift 条件配置通过语法检查，不能代替 Xcode 编译。两端都增加了脱敏诊断。没有真机、Apple 平台构建、BLE 唤醒、相册写入或实际速度数据。

## 0.5.0

Android 版本码 5，Swift 在连接前显式启用 C++ 的受限重连。首次连接可重试，已有会话重连需要原机非空序列号、型号和固件匹配。关注拍摄时文件暂未就绪、手动批量及自动轮询。尼康资料和真机清单见 BLE_RESEARCH.md，未实现 BLE 唤醒。Linux 上 Android 34 Java 编译成功，32 项模拟测试全部通过，包括两端各 128 次连续原图下载、忙碌等待、掉线和换机停止。没有相册写入、真机或 Xcode 验证。

## 0.4.0

从 Drive 中 v0.3.0 的 bundle 恢复 main，基线 39ae906，21 项回环测试通过。加入两端图库、会话缩略图缓存、长按预览、当前文件进度及速度采样。Android 版本码 4，签名工具改为本地交互输入。使用 JDK 17 和 Android 34 平台库编译 Java，Linux 上完整模拟测试 24 项通过、零跳过，包括缓存命中、整图和分块续传的字节回调。未构建 APK、未使用 Xcode、未进行真机验证。备份为各版本标签对应的完整 Git bundle 和 git archive 快照。

## 0.3.0 历史基线

- Android 源码在 android/，本地测试包使用 dev.zlink，版本号 3。提供系统 Wi-Fi 选网入口、图库跨页多选、保存到 Pictures/ZLink、诊断和断线恢复。上次发布的 0.3 APK 的 SHA-256 为 4574c5c79d199c77f9a17605e11ed1dc54467a23a8258df8b6373c55d3f7e06b。
- iOS 原生工程在 ios/，使用 SwiftUI、PhotoKit 和 C++。普通配置手动连接 Wi-Fi，Hotspot 配置需要 Apple 的 Hotspot Configuration 签名能力。该工程在 Windows 只做过静态检查和 C++ 核心联调，未在 Xcode 中完成构建、签名或设备验证。
- 两端的自动传图以现有句柄为起点，在前台轮询新增 JPEG。大文件按 2 MiB 分块，保留中断前已确认的分块，重试时检查文件信息和缓存前缀。
- Python 标准库实现的电脑客户端和局域网中转入口为 transfer.py。默认仅回环监听。simulator.py 用于本机模拟相机，仅提供测试 JPEG 和虚拟 NEF，不可当作相机速度或 RAW 解码验证。
- 在 Windows 使用 Java 测试类和 C++ 动态测试库，0.3 版的 21 项模拟测试通过。没有实际连接过用户的 Z50II、安卓手机或 iPhone。没有蓝牙唤醒、专有配对或锁屏后台传输的实测结果。

## 接续工作顺序

1. 确认恢复出的仓库分支、标签与干净状态，先在回环网络上跑回归测试。注意查看 skipped 数量，缺少编译产物会跳过 Java 和 C++ 相关测试。
2. 首次真机联调优先验证安卓连接相机热点、握手、文件列表和单张 JPEG 保存。再测试 NEF、批量、短暂断线、自动传图和速度。用户可提供「诊断」文本、固件与系统版本，勿收集密码、照片、序列号。拿不到真机时请明确列出尚未验证的项目。
3. iOS 在有 Xcode 的 Mac 上运行 bash ios/check-mac.sh，再配合 Apple 签名进行真机测试。蓝牙唤醒仍需核实机型支持及官方接入方法。
4. 每次修改保留原有编码和用户改动。Windows 原机开启透明加密，使用已授权 Git 读取工作区和校验补丁。C/C++ 优先使用项目配置，原机默认 clang-format 19.1.0 和 E:/LLVM/bin/.clang-format。其他环境缺少配置时不要随意重排。不要改动全局 Git 或系统安全设置。

## 仓库和测试

本地远端名为 github。GitHub 的 main 从 885a28b 开始，文件树与本地 v0.7.0（fd0a906）一致。早期构建脚本含固定测试口令，原历史和原标签仅在本地及既有 Git 备份中保留。两个 main 的提交历史相互独立。后续同步时先核实私有状态，获取远端最新提交，在 github/main 基础上按需挑选新提交，核对差异后以快进方式推送。不要把原历史或旧标签推到 GitHub。

历史起点是从 0.3 工作区创建的首个 Git 快照，未重建发布前的提交历史。原始对话未复制，本文用于交接。Google Drive 上的备份不随提交自动更新。严禁将测试签名私钥、个人配置、访问码或照片放入仓库。若要让后续 APK 覆盖已安装的 0.3，请在原机使用现有本地测试密钥构建。新生成的签名不能覆盖原包。

完整 Linux 测试使用 README.md 中的 bash tests/check-linux.sh。没有 Swift 工具链时可以用以下命令，未构建的 Swift 检查会跳过。test_native.py 对非 Windows 平台使用固定的 .dylib 文件名，因此这里的 Linux ELF 动态库也按该文件名生成。

```sh
mkdir -p build/classes
javac --release 8 -encoding UTF-8 -d build/classes android/Camera.java tests/Check.java
g++ -std=c++17 -pthread -Wall -Wextra -fPIC -shared ios/ZLinkCore.cpp -o build/libZLinkCore.dylib
python3 -B -m unittest -v
```

如果只有 Python，可先执行 python3 -B -m unittest -v test_transfer。编译产物和 APK 保持在本地，不加入 Git。
