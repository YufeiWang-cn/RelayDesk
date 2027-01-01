# 在本机启动 RelayDesk

[English](launch.en.md) · [项目说明](../README.md) · [操作手册](guide.md)

从可信来源下载并解压仓库，或用 Git 克隆。请选择可写目录，路径可以包含中文和空格。启动脚本只在 `127.0.0.1` 监听，消息在本机模拟投递。升级已有项目时，请先停止服务并备份项目根目录的 `data/`。

## 准备环境

建议选用 **JDK 17、Maven 3.9、Node.js 22 LTS（22.12 以上）及其自带的 npm**。在新开的终端运行下面的命令，确认都可用。PowerShell 若无法执行 `npm.ps1`，可用 `npm.cmd -v`。

```sh
java -version
javac -version
mvn -v
node -v
npm -v
```

- 首次构建需要 JDK 17 或更高版本及 Maven 3.6.3 或更高版本。请让 `JAVA_HOME`、`java`、`javac` 及 `mvn -v` 显示的 Java 版本一致。[Spring Boot 3.5 要求](https://docs.spring.io/spring-boot/3.5/system-requirements.html)和 [Temurin 平台列表](https://adoptium.net/supported-platforms/)可用于选型。
- 前端使用 [Vite](https://vite.dev/guide/)，Node 的版本范围为 `^20.19.0 || >=22.12.0`。20 系列已[停止维护](https://nodejs.org/en/about/previous-releases)，21 系列及 22.0–22.11 不满足要求。项目使用[第 3 版锁文件](https://docs.npmjs.com/cli/v11/configuring-npm/package-lock-json/#lockfileversion)，需要 npm 7 或更高版本。

以下是 [Node.js 22 官方二进制的平台条件](https://github.com/nodejs/node/blob/v22.x/BUILDING.md#platform-list)。其他版本或 JDK 发行版可能有更高要求。请使用仍在维护的系统和匹配处理器的原生工具。

| 平台 | 旧系统限制和注意事项 |
|---|---|
| Windows x64 | 建议 Windows 11。Node 22 的一级支持从 Windows 10 或 Server 2016 开始。 |
| Windows ARM64 | 使用 Windows 11 ARM64、原生 ARM64 版 Node.js 22 和 [Microsoft OpenJDK 17（Windows AArch64）](https://learn.microsoft.com/zh-cn/java/openjdk/download#openjdk-17)。执行 `node -p "process.arch"` 应显示 `arm64`，`mvn -v` 中的架构应为 `aarch64`。 |
| macOS Intel、Apple Silicon | Node 22 要求 macOS 11 或以上。Intel 选 x64，Apple Silicon 选 arm64 或 aarch64。 |
| Linux x64、arm64 | 建议 Ubuntu 22.04 及以上或 Debian 12 及以上。Node 22 的常规 GNU/Linux 发行包要求内核 4.18、glibc 2.28、libstdc++ 6.0.25 或更高版本。请检查发行版自带的 Node 版本。 |

在 Linux 上依次运行 `uname -m`、`node -p "process.arch"` 和 `mvn -v`。x64 对应 `x86_64`、`x64`、`amd64`，ARM64 对应 `aarch64`、`arm64`、`aarch64`。最后一项请查看 Maven 使用的 Java 架构。参见[启动验证](verification.md)。

在默认使用 `C` 或 `POSIX` 的精简 Linux 环境中，`start.sh` 会为本次启动启用 `C.UTF-8`，让 Java 和 Maven 正确识别中文路径。该设置只影响脚本及其子进程。

## 启动和停止

| 平台 | 在项目根目录操作 | 指定英文的终端命令 |
|---|---|---|
| Windows | 双击 [start.cmd](../start.cmd) | `.\start.cmd --lang=en` |
| macOS | 双击 [start.command](../start.command) | `./start.command --lang=en` |
| Linux | 在终端执行 [start.sh](../start.sh) | `./start.sh --lang=en` |

从压缩包解压后若缺少执行权限，macOS 和 Linux 可执行 `chmod +x start.sh start.command`，也可以直接用 `sh ./start.sh`。Finder 打开时若找不到开发工具，请在已配置好 PATH 的终端运行 `./start.command`。所有平台都可以执行 `node scripts/start.mjs`。

首次启动会联网补齐依赖、构建工作台、运行 Java 测试并打包单个 JAR。等启动核对完成后，脚本会尝试打开默认浏览器。没有自动打开时，按终端显示的地址访问，默认是 [http://127.0.0.1:8080](http://127.0.0.1:8080)。保留终端窗口，按 **Ctrl+C** 停止并等待退出。

Windows 如出现“终止批处理操作吗 (Y/N)?”，待服务输出关闭完成的提示后按 Y 并回车。终端可能将键盘中断记为非零退出码。重启前确认原窗口的服务已经退出。

后续源码和 JAR 摘要都匹配时，启动只需 Node 和 Java 运行时。若端口上已有就绪的 RelayDesk，脚本会打开已有实例，更新源码后请先停止原服务。其他应用占用端口时会提示更换端口。更换端口仍使用同一份 H2 数据，请勿同时启动两个进程读写同一目录。

| 参数 | 用途 |
|---|---|
| `--lang=zh` 或 `--lang=en` | 指定启动提示和打开的工作台语言。未指定时脚本提示跟随系统区域，工作台保留浏览器记住的选择，首次默认为中文。第三方工具的日志使用各自的语言。 |
| `--port=8081` | 在指定的空闲本机端口上运行。 |
| `--no-browser` | 不自动打开浏览器。适合无桌面环境的终端。 |
| `--build-only` | 准备可运行的 JAR 后退出。 |
| `--rebuild` | 强制重建并验证。可与 `--build-only` 组合。 |

如果系统只能运行 Java，可在受支持的机器上完成构建，把 `server/target/relaydesk-0.1.0.jar` 放入目标机器的独立工作目录，再执行 `java -jar relaydesk-0.1.0.jar --server.address=127.0.0.1`。目标机器仍需兼容的 Java 17 或更高版本。直接运行 JAR 时，H2 位于启动目录的 `data/`。
