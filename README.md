# Parted

Parted 是一个大文件分片与合并工具。Java 核心负责流式拆分、合并和 SHA-256 校验，Electron 提供拖拽式桌面界面；Windows 安装包内置精简 Java 运行时。

## 功能

- 把任意文件拖入窗口即可拆分，分片大小支持预设或自定义 KB / MB / GB
- 一次拖入或选择多个文件批量拆分，共用分片大小，单个文件失败不中止批次
- 支持拖入文件夹递归添加；合并模式可整目录发现 .part，并可选择缺少分片
- 任务可暂停、继续、取消；取消后清理未完成分片，拆分先写 `.parttmp` 再原子改名
- 每个 `.part` 文件带 512 字节头，记录原文件 SHA-256、分片序号、分片总数、原始大小等
- 任意单个分片都能独立读出完整元数据
- 拖入 `.part` 自动进入合并模式；缺片、重复片、损坏片会被识别
- 合并时重新计算 SHA-256，并校验 v2 分片级 CRC32；可定位损坏分片并恢复原文件时间
- 拆分 / 合并前检查目标磁盘空间
- 安装包注册 `.part` 文件关联
- 安装后注册 `parted-cli` 命令，支持 split / merge / inspect / verify 和 JSON / JSONL 输出
- 支持 Windows、macOS 与 Debian / Ubuntu；各平台安装包内置对应的精简 Java 运行时
- 窗口按钮：Windows 使用系统标题栏按钮，macOS 使用系统红绿灯，Linux 使用系统窗口边框
- 界面使用 JetBrains Mono 字体

## 安装

支持平台：

| 平台 | 安装包 | `parted-cli` |
| --- | --- | --- |
| Windows 10 / 11 x64 | NSIS `.exe` | 安装时写入当前用户 PATH |
| macOS（Apple Silicon / Intel） | `.dmg` / `.zip` | 首次启动尝试链接到 `/usr/local/bin` 或 `~/.local/bin` |
| Debian / Ubuntu x64 | `.deb`（另有 AppImage） | `.deb` 安装到 `/usr/bin/parted-cli` |

Release 提供 Windows、macOS（arm64）和 Debian / Ubuntu 安装包；其他架构或平台需要在对应系统上构建（见下文“从源码构建”）。

Windows：

1. 打开 [Releases](https://github.com/SushiDecoding/parted/releases/latest)
2. 下载 `Parted.Setup.1.5.0.exe`
3. 运行安装程序。默认按当前用户安装，不需要管理员权限
4. 安装后双击 `.part` 文件会用 Parted 打开

各平台安装包的 SHA-256 会列在 GitHub Release 页面。

安装包未签名，Windows SmartScreen 可能提示“未知发布者”。选择“更多信息 → 仍要运行”即可。

macOS：

1. 打开 dmg，把 Parted 拖入“应用程序”
2. 首次启动若被 Gatekeeper 拦截，在图标上右键选择“打开”
3. 应用启动后会尝试把 `parted-cli` 链接到 `/usr/local/bin`；没有写权限时链接到 `~/.local/bin/parted-cli`，需要自行加入 PATH：

```sh
export PATH="$HOME/.local/bin:$PATH"
```

从 dmg 直接运行（未复制到“应用程序”）时不会创建链接。

Debian / Ubuntu：

```bash
sudo apt install ./parted_1.5.0_amd64.deb
parted-cli --version
```

`.deb` 会把图形程序注册为 `parted-desktop`，避免与系统自带的 GNU `parted` 冲突；`parted-cli` 安装到 `/usr/bin`，首次启动会把 `.part` 的默认打开方式设为 Parted。AppImage 不注册文件关联和命令，需要命令行时请使用 `.deb`。

建议通过系统包管理器安装时校验下载的安装包 SHA-256。

## 使用

### 拆分文件

1. 把文件或文件夹拖入窗口，或点击“选择文件…”。文件夹会递归展开
2. 在文件列表中确认待拆分文件；可继续“添加文件…”，或移除单个文件 / 清空列表
3. 选择预设分片大小，或选择“自定义”后输入数值和单位；所有文件共用该大小
4. 输出目录可统一指定，默认写入各自源文件目录
5. 点击“开始拆分（N 个文件）”

批次按文件顺序执行，每个文件会显示待拆分、拆分中、完成、失败或已取消。拆分过程中可以暂停、继续或取消当前任务；单个文件失败不会中止其余文件。取消后会清理 `.parttmp` 和未完成的分片。

输出命名为 `原文件名.0001.part`、`原文件名.0002.part` 等。分片大小指每个分片的数据区大小，不包含 512 字节文件头。

### 查看与合并分片

- 把任意一个 `.part` 拖入窗口，会显示原始文件名、总大小、序号 / 总数和 SHA-256
- 可以把整个文件夹拖入合并模式，或点击“选择目录…”自动发现目录中的 `.part`
- 缺片时会列出缺少的序号；可以继续拖入，或点击“选择缺少分片…”
- 分片完整后点击“合并为文件…”，选择保存路径；合并可暂停、继续或取消
- 合并完成后会显示“SHA-256 校验通过”

合并会检查：

- 所有分片的 SHA-256、分片总数、总大小一致
- 序号完整且无重复
- 分片物理大小与头部记录一致
- v2 分片的每片 CRC32（可定位损坏分片）
- 合并结果 SHA-256 与文件头一致

## 命令行（CLI）

安装后会把 `parted-cli` 所在目录加入当前用户的 PATH。安装前已经打开的终端需要重新打开，或者直接使用安装目录下的 `cli\parted-cli.cmd`。macOS / Linux 使用应用目录下的 `cli/parted-cli`（macOS 首次启动会自动创建链接；Linux `.deb` 安装到 `/usr/bin`）。

```bat
parted-cli split "D:\files\a.mkv" --size 100MB --out "D:\parts"
parted-cli split "D:\files\a.mkv" "D:\files\b.iso" --size 100MB --json
parted-cli split "D:\files\a.mkv" --size 100MB --dry-run --json
parted-cli split "D:\files\a.mkv" --size 100MB --out "D:\parts" --jsonl
parted-cli inspect "D:\parts\a.mkv.0001.part" --json
parted-cli verify "D:\parts\a.mkv.0001.part" ... --json
parted-cli merge "D:\parts\a.mkv.0001.part" ... --output "D:\a.mkv" --json
```

也支持简写形式：`parted-cli <文件> [--size ...]`，等同于 `split`。

选项：

- `--size`：分片数据区大小，支持 `B/KB/MB/GB/TB`，默认 `100MB`
- `--out`：split 输出目录；默认写入各自源文件目录
- `--output`：merge 输出文件；默认使用分片旁的原始文件名
- `--overwrite`：覆盖已有分片或输出文件
- `--dry-run`：只输出分片计划、已有冲突、所需空间和可用空间，不写文件
- `--json`：仅输出一个 ASCII 安全 JSON 对象到 stdout
- `--jsonl`：逐行输出 JSON 事件（`start` / `progress` / `file` / `done`）
- `--quiet`：不输出人类可读的进度信息

`--json` 与 `--jsonl` 互斥。`verify` 会逐片校验 v2 CRC32 和整文件 SHA-256，不写输出文件。

JSON 示例（split）：

```json
{"ok":true,"command":"split","total":1,"succeeded":1,"failed":0,"files":[{"path":"...","ok":true,"partCount":3,"size":123,"sha256":"...","parts":["..."]}]}
```

退出码：`0` 成功，`1` 处理失败，`2` 参数错误，`3` 内部错误。

### 文件头格式

每个分片以 512 字节固定头部开始，所有整数为大端序；数据区紧跟在头部之后。

| 偏移 | 长度 | 字段 |
| ---: | ---: | --- |
| 0 | 8 | 魔数 `PARTEDv1` |
| 8 | 2 | 格式版本（1 或 2；1.4 起写 v2） |
| 10 | 2 | flags（保留） |
| 12 | 4 | 分片序号（从 1 开始） |
| 16 | 4 | 分片总数 |
| 20 | 8 | 本分片数据区长度 |
| 28 | 8 | 原文件总大小 |
| 36 | 8 | 配置的分片大小 |
| 44 | 32 | 原文件 SHA-256 |
| 76 | 2 | 原文件名长度（UTF-8 字节数） |
| 78 | 200 | 原文件名 |
| 278 | 4 | 本片数据区 CRC32（v2） |
| 282 | 8 | 原文件修改时间（毫秒，v2） |
| 290 | 218 | 保留 |
| 508 | 4 | 头部 CRC32（覆盖 0–507 字节） |

v1 分片不包含 278 / 282 字段，仍可被 1.4 读取和合并；v2 分片需要 Parted 1.4 或更高版本。

## 从源码构建

要求：

- JDK 17+（需要 `javac`、`jar`、`jlink`）
- Node.js 22+
- npm

```bash
npm install
npm run dev          # 构建 Java 核心并启动 Electron
npm run test:java    # 运行 162 项 Java 自测
npm run dist         # 构建当前平台的安装包（输出到 release/）
```

按平台构建：

```bash
npm run dist:win     # Windows NSIS x64
npm run dist:mac     # macOS dmg + zip（需在 macOS 上运行）
npm run dist:linux   # Debian/Ubuntu deb + AppImage（需在 Linux 上运行）
```

安装包内置的 Java 运行时由 `jlink` 生成，只能对应当前操作系统和 CPU 架构，因此各平台需要在各自系统上构建。`.github/workflows/build.yml` 提供了 Windows / macOS / Ubuntu 的构建矩阵，产物在 Actions 的 Artifacts 中下载。

开发时也可以直接使用仓库内的 CLI 启动器（构建 Java 核心后即可）：

```bash
npm run build:java
cli\parted-cli.cmd --help     # Windows
sh cli/parted-cli --help      # macOS / Linux
```

`npm run dist` 会依次构建图标、Java jar、精简 JRE（jlink）和安装包。安装包内已包含运行时，最终用户不需要单独安装 Java。

如果 Electron 或 electron-builder 下载失败，可以设置镜像：

```bash
export ELECTRON_MIRROR=https://npmmirror.com/mirrors/electron/
export ELECTRON_BUILDER_BINARIES_MIRROR=https://npmmirror.com/mirrors/electron-builder-binaries/
```

Windows PowerShell 使用 `$env:ELECTRON_MIRROR="..."` 的形式。

## 项目结构

```text
core/src/main/java/com/parted/   Java 核心（头部、拆分、合并、HTTP API）
core/src/test/java/com/parted/   Java 自测
electron/                        Electron 主进程、preload、Java 进程管理
ui/                              渲染层、样式、JetBrains Mono 字体
cli/                             parted-cli 启动器（Windows .cmd / POSIX sh）
scripts/                         构建、打包、测试脚本
build/                           图标、NSIS 与 deb 安装脚本
.github/workflows/               Windows / macOS / Linux 构建矩阵
```

## 已知说明

- Windows / macOS / Debian 系的安装包需要在对应系统上构建；跨平台使用同一份 Java 核心和分片格式
- macOS 安装包未签名、未公证，首次启动需要右键打开；当前 Release 为 arm64 构建，Intel Mac 需自行构建
- Linux 图形程序安装为 `parted-desktop`；AppImage 不注册 `.part` 关联和 `parted-cli`
- Windows / macOS 安装包未签名，可能出现系统安全提示
- 安装包不进入 Git 仓库（发布资产单独上传）
- Windows 的 `parted-cli` 注册到当前用户 PATH；已打开的终端需要重开才能识别
- macOS 的 `parted-cli` 链接在 `/usr/local/bin` 或 `~/.local/bin`，后者可能需要手动加入 PATH
- 1.4 起新分片为 v2 格式；1.3 及更早版本无法读取 v2 分片，请升级
- 取消任务会清理未完成分片；进程被强杀遗留的 `.parttmp` 会在下次同目录拆分时清理

## License

MIT，见 [LICENSE](LICENSE)。
