# 阅读器

一个本地运行的小说阅读器，包含 **Linux 桌面版** 和 **Android 版** 两个客户端：

- **Linux 桌面版**：Python + PySide6 图形界面，入口是 `ui.py` 和启动脚本 `阅读器`。
- **Android 版**：原生 Java，不依赖 Gradle，源码在 `android/`，用 `android/build_apk.sh` 直接编译出 APK。

> [!IMPORTANT]
> **本项目仅供学习和技术交流使用，禁止用于商业用途或传播盗版内容。**
> 请遵守当地法律法规和目标网站的服务条款，支持正版阅读。
> 因使用本项目产生的任何后果由使用者自行承担。
>
> `vendor/`、`android/prebuilt/` 中的第三方组件版权归各自作者所有，请按各自许可证使用。

## 目录结构

```text
.
├── ui.py                     # Linux 桌面版主程序（PySide6）
├── fanqie.py                 # 番茄接口 / 命令行工具
├── fqnet.py                  # 网络请求封装
├── bridge.py                 # 手机通过 Wi-Fi 调用电脑签名服务
├── solve_font.py             # 字体混淆还原工具（可选，需要 numpy）
├── 阅读器                     # Linux 桌面版启动脚本
├── 签名服务                   # 启动 unidbg 本地签名服务
├── 启动手机签名服务            # 启动 bridge.py
├── 启动命令.txt               # 功能说明和常用命令
├── 手机本地签名说明.md         # Android 本地签名说明
├── requirements.txt          # Linux 桌面版 Python 依赖
├── assets/                   # 字体、PUA 映射等资源
├── doc/                      # 书源原始配置参考（七猫 / 速读谷 JSON）
├── android/                  # Android 工程
│   ├── src/                  # Java 源码
│   ├── res/                  # 布局、颜色、图标
│   ├── assets/               # APK 内置资源
│   ├── jni/                  # 本地签名桥 C 源码
│   ├── prebuilt/             # arm64 预编译 .so
│   ├── libs/                 # PDFBox AAR
│   ├── AndroidManifest.xml
│   └── build_apk.sh          # 无 Gradle 构建脚本
├── data/                     # 运行时数据（已忽略）
├── out/                      # 导出的整本 txt（已忽略）
└── vendor/                   # 第三方签名服务 jar（已忽略）
```

## 未纳入仓库的文件

下面这些文件/目录已经在 `.gitignore` 中排除，需要在本机自行准备：

| 路径 | 说明 |
| --- | --- |
| `.venv/` | Python 虚拟环境，按下面步骤重建 |
| `.jdk/` | JDK 17。构建脚本和 `签名服务` 会优先使用它，也可以用系统 JDK 17 |
| `vendor/unidbg-boot-server-*.jar` | 第三方 unidbg 签名服务，约 350MB，超过 Git 平台单文件限制 |
| `data/` | 书架、设备标识、目录和章节缓存（含隐私信息，不要上传） |
| `out/` | 导出的整本 txt |
| `logs/`、`target/`、`vendor/*.log` | 运行日志 |
| `android/build/`、`*.apk` | 构建产物 |
| `android/debug.keystore` | 调试签名，`build_apk.sh` 缺失时会自动生成 |
| `阅读器.desktop` | 本机桌面启动器，参考 `阅读器.desktop.example` |

第三方签名 jar 可参考 [mtongle/fqnovel-unidbg](https://github.com/mtongle/fqnovel-unidbg) 获取，放到 `vendor/` 下即可。

## Linux 桌面版

需要 Python 3.10+（开发环境是 3.13）和 JDK 17。

```bash
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt

./阅读器                # 后台启动，日志在 logs/reader.log
./阅读器 --foreground   # 前台启动，方便看报错
```

需要读取锁定章节时，先启动本地签名服务：

```bash
./签名服务              # 默认 8099，需要 vendor/ 下的 unidbg jar
```

桌面启动器：

```bash
cp 阅读器.desktop.example 阅读器.desktop
# 编辑 Exec / Path 为你的实际项目路径
```

## Windows 桌面版

需要 Python 3.12、[Inno Setup 7](https://jrsoftware.org/isdl.php)（只有做安装包时才需要）。

打包 exe（PyInstaller，onedir）：

```powershell
.venv\Scripts\pip install -r requirements.txt pyinstaller pypdf
.venv\Scripts\pyinstaller.exe --noconfirm --clean yuedu.spec
# 产物：dist\阅读器\阅读器.exe 与 _internal\
```

做安装包（Inno Setup，向导里可以自己选安装位置，默认 `Program Files\yuedu`）：

```powershell
# 先把 JRE 17 解压到 .jdk\（bin\java.exe），并准备好 vendor\unidbg-boot-server-0.0.7.jar
powershell -ExecutionPolicy Bypass -File build_installer.ps1
# 产物：dist\installer\阅读器-1.0.0-安装程序.exe
```

安装后程序把 `data\`、`out\` 写在 exe 同级目录，安装包会给自己授予当前用户组的修改权限。
卸载时可以选择是否保留书架和导出文件。

## Android 版

构建前需要：

- Android SDK（`ANDROID_HOME`，默认 `~/android-sdk`）
- `build-tools`（脚本会自动选最新版本）
- `platforms/android-34`
- NDK（可选，用于编译 `libsignbridge.so`；没有 NDK 时会跳过）

```bash
cd android
./build_apk.sh
```

产物在项目根目录：`阅读器.apk`。

Android 版的签名在手机本地完成，依赖：

- `android/prebuilt/arm64-v8a/libmetasec_ml.so`
- `android/assets/ms_16777218.bin`
- `android/assets/pua_map.json`

内置书源配置在 `android/assets/sources/`（`qimao.json`、`sudugu.json`），
App 内「设置 → 书源管理」还可以继续导入其它 Legado / 七猫书源 JSON。
`doc/` 下保留原始书源配置，作为精简内置配置的参考。

## 数据说明

- `data/` 保存书架、阅读进度、设备标识和章节缓存，属于本机私有数据，已从 Git 排除。
- `out/` 保存导出的整本小说 txt，同样已排除。
- 删除 `data/` 会丢失书架和阅读进度；只想清理缓存时，请先备份 `data/shelf.json`。

## 免责声明

本项目仅用于编程学习、技术研究和交流，不提供任何小说内容，也不鼓励任何侵犯版权的行为。

- 请勿将本项目用于商业用途。
- 请遵守目标网站的服务条款和当地法律法规。
- 请在试用后删除本地缓存和导出的内容，支持正版阅读。
- 项目中的第三方组件（unidbg、`libmetasec_ml.so`、PDFBox 等）版权归各自作者所有。
- 使用本项目产生的任何直接或间接后果，由使用者自行承担。
