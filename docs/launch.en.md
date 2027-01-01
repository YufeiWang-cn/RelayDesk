# Run RelayDesk locally

[中文](launch.md) · [Project overview](../README.en.md) · [User guide](guide.en.md)

Clone the repository or extract a trusted archive into a writable directory. Spaces and Chinese characters in the path are supported. The server binds to `127.0.0.1` and simulates delivery locally. Before upgrading an existing copy, stop the server and back up the `data/` directory in the project root.

## Prerequisites

We recommend **JDK 17, Maven 3.9, Node.js 22 LTS (22.12 or later) and its bundled npm**. In a new terminal, check the following commands. In PowerShell, use `npm.cmd -v` if `npm.ps1` is unavailable.

```sh
java -version
javac -version
mvn -v
node -v
npm -v
```

- The first build requires JDK 17 or later and Maven 3.6.3 or later. Make sure `JAVA_HOME`, `java`, `javac` and the Java runtime reported by `mvn -v` refer to the same JDK. See [Spring Boot 3.5 requirements](https://docs.spring.io/spring-boot/3.5/system-requirements.html) and [Temurin platforms](https://adoptium.net/supported-platforms/).
- The console uses [Vite](https://vite.dev/guide/) and requires Node `^20.19.0 || >=22.12.0`. Node 20 has reached [end of life](https://nodejs.org/en/about/previous-releases). Node 21 and 22.0–22.11 fall outside this range. Use npm 7 or later for the [version 3 lockfile](https://docs.npmjs.com/cli/v11/configuring-npm/package-lock-json/#lockfileversion).

The following limits apply to [official Node.js 22 binaries](https://github.com/nodejs/node/blob/v22.x/BUILDING.md#platform-list). Other Node versions or JDK distributions may require newer systems. Choose a maintained OS and native tools for the CPU.

| Platform | Compatibility notes |
|---|---|
| Windows x64 | We recommend Windows 11. Node 22 Tier 1 support starts at Windows 10 or Server 2016. |
| Windows ARM64 | Use Windows 11 ARM64 with native ARM64 Node.js 22 and [Microsoft OpenJDK 17 for Windows AArch64](https://learn.microsoft.com/en-us/java/openjdk/download#openjdk-17). Check that `node -p "process.arch"` reports `arm64` and `mvn -v` reports `aarch64`. |
| macOS Intel and Apple Silicon | Node 22 requires macOS 11 or later. Use x64 for Intel and arm64 or aarch64 for Apple Silicon. |
| Linux x64 and arm64 | We recommend Ubuntu 22.04 or later or Debian 12 or later. Standard GNU/Linux builds of Node 22 need at least kernel 4.18, glibc 2.28 and libstdc++ 6.0.25. Check the version of Node included with the distribution. |

On Linux, run `uname -m`, `node -p "process.arch"` and `mvn -v`. Expect `x86_64`, `x64`, `amd64` on x64 and `aarch64`, `arm64`, `aarch64` on ARM64. For the last value, check the Java architecture reported by Maven. See the [launch checks](verification.en.md).

On minimal Linux systems using the `C` or `POSIX` locale, `start.sh` selects `C.UTF-8` so Java and Maven can read paths containing Chinese characters. The change applies only to the launcher and its child processes.

## Start and stop

| Platform | From the project root | Start in English |
|---|---|---|
| Windows | Double-click [start.cmd](../start.cmd) | `.\start.cmd --lang=en` |
| macOS | Double-click [start.command](../start.command) | `./start.command --lang=en` |
| Linux | Run [start.sh](../start.sh) in a terminal | `./start.sh --lang=en` |

If extracting an archive removed execute permissions, run `chmod +x start.sh start.command` on macOS or Linux, or use `sh ./start.sh`. If Finder cannot locate the build tools, run `./start.command` from a terminal with the tools on PATH. The command `node scripts/start.mjs` works across platforms.

The first run downloads missing dependencies, builds the console, runs the Java tests and produces a single JAR. Once startup checks finish, the launcher tries to open your default browser. If needed, visit the address in the terminal, usually [http://127.0.0.1:8080](http://127.0.0.1:8080). Keep the terminal open. To stop the server, press **Ctrl+C** and wait for it to exit.

On Windows, if you see “Terminate batch job (Y/N)?”, wait for the service to finish shutting down, then press Y and Enter. The terminal may report the keyboard interruption as a nonzero exit code. Check that the old service has stopped before restarting.

When both source and JAR checksums match, subsequent launches need only Node and the Java runtime. If a ready RelayDesk instance already occupies the port, the launcher opens that instance. Stop the old server after updating the source. If another application owns the port, choose a free port. Changing the port keeps the same H2 data directory. Run only one server per directory.

| Option | Effect |
|---|---|
| `--lang=en` or `--lang=zh` | Choose the launcher and console language. Without a flag, prompts follow the system locale and the console uses the browser's saved choice, initially Chinese. Third-party tools keep their own log language. |
| `--port=8081` | Choose a free local port. |
| `--no-browser` | Leave the browser closed, useful on a headless machine. |
| `--build-only` | Prepare the runnable JAR and exit. |
| `--rebuild` | Force a fresh build and verification. Can be combined with `--build-only`. |

For a Java-only workstation, build on a supported machine and copy `server/target/relaydesk-0.1.0.jar` to a dedicated working directory on the target. Run `java -jar relaydesk-0.1.0.jar --server.address=127.0.0.1`. The target still needs a compatible Java 17 or later runtime. When launching the JAR directly, H2 uses `data/` under the current working directory.
