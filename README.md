# Parted

Parted 是一个大文件分片与合并工具。Java 核心负责流式拆分、合并和 SHA-256 校验，Electron 提供拖拽式桌面界面；Windows 安装包内置精简 Java 运行时。

## 功能

- 把任意文件拖入窗口即可拆分，分片大小支持预设或自定义 KB / MB / GB
- 一次拖入或选择多个文件批量拆分，共用分片大小，单个文件失败不中止批次
- 每个 `.part` 文件带 512 字节头，记录原文件 SHA-256、分片序号、分片总数、原始大小等
- 任意单个分片都能独立读出完整元数据
- 拖入 `.part` 自动进入合并模式；缺片、重复片、损坏片会被识别
- 合并时重新计算 SHA-256，校验失败会删除未完成的输出文件
- 安装包注册 `.part` 文件关联
- Windows 原生窗口按钮与 JetBrains Mono 字体

## 安装

系统要求：Windows 10 / 11 x64。

1. 打开 [Releases](https://github.com/SushiDecoding/parted/releases/latest)
2. 下载 `Parted.Setup.1.2.0.exe`
3. 运行安装程序。默认按当前用户安装，不需要管理员权限
4. 安装后双击 `.part` 文件会用 Parted 打开

1.2.0 安装包 SHA-256：

```text
63b201e2964ab6574655772a93ef0a3d3e6d895cf6f414714a657bd0aa4b4089
```

安装包未签名，Windows SmartScreen 可能提示“未知发布者”。选择“更多信息 → 仍要运行”即可。

## 使用

### 拆分文件

1. 把文件拖入窗口，或点击“选择文件…”。支持一次拖入或选择多个文件
2. 在文件列表中确认待拆分文件；可继续“添加文件…”，或移除单个文件 / 清空列表
3. 选择预设分片大小，或选择“自定义”后输入数值和单位；所有文件共用该大小
4. 输出目录可统一指定，默认写入各自源文件目录
5. 点击“开始拆分（N 个文件）”

批次按文件顺序执行，每个文件会显示待拆分、拆分中、完成或失败。单个文件失败不会中止其余文件。完成后可以按文件复制 SHA-256、打开输出目录，并查看每个文件的分片数和大小。

输出命名为 `原文件名.0001.part`、`原文件名.0002.part` 等。分片大小指每个分片的数据区大小，不包含 512 字节文件头。

### 查看与合并分片

- 把任意一个 `.part` 拖入窗口，会显示原始文件名、总大小、序号 / 总数和 SHA-256
- 缺片时会列出缺少的序号，继续拖入其余分片即可补齐
- 分片完整后点击“合并为文件…”，选择保存路径
- 合并完成后会显示“SHA-256 校验通过”

合并会检查：

- 所有分片的 SHA-256、分片总数、总大小一致
- 序号完整且无重复
- 分片物理大小与头部记录一致
- 合并结果 SHA-256 与文件头一致

### 文件头格式

每个分片以 512 字节固定头部开始，所有整数为大端序；数据区紧跟在头部之后。

| 偏移 | 长度 | 字段 |
| ---: | ---: | --- |
| 0 | 8 | 魔数 `PARTEDv1` |
| 8 | 2 | 格式版本（当前为 1） |
| 10 | 2 | flags（保留） |
| 12 | 4 | 分片序号（从 1 开始） |
| 16 | 4 | 分片总数 |
| 20 | 8 | 本分片数据区长度 |
| 28 | 8 | 原文件总大小 |
| 36 | 8 | 配置的分片大小 |
| 44 | 32 | 原文件 SHA-256 |
| 76 | 2 | 原文件名长度（UTF-8 字节数） |
| 78 | 200 | 原文件名 |
| 278 | 230 | 保留 |
| 508 | 4 | 头部 CRC32（覆盖 0–507 字节） |

## 从源码构建

要求：

- JDK 17+（需要 `javac`、`jar`、`jlink`）
- Node.js 22+
- npm

```bash
npm install
npm run dev          # 构建 Java 核心并启动 Electron
npm run test:java    # 运行 116 项 Java 自测
npm run dist         # 生成 Windows NSIS 安装包（输出到 release/）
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
scripts/                         构建与测试脚本
```

## 已知说明

- 当前发布 Windows x64 版本；macOS / Linux 构建配置已保留但未测试
- 安装包未签名，可能出现 SmartScreen 提示
- 安装包不进入 Git 仓库（发布资产单独上传）

## License

MIT，见 [LICENSE](LICENSE)。
