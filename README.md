# 契舟 SpecFerry

接口调试、契约管理和文档协作工具。Web 工作台与 Electron 桌面端共享 Vue 前端，服务端使用 Spring Boot。

| 目录 | 内容 |
| --- | --- |
| [frontend](frontend/) | Vue 3、Vite、Electron，使用 Node.js 26 和 pnpm 12 |
| [backend](backend/) | JDK 17、Gradle Wrapper、MySQL 8.4 |

在线项目可从接口清单或文档页提问。默认只检索文档，按项目启用 AgentScope 模型调用的方法见[接口助手使用与配置](docs/assistant.md)。

## 本地开发

在 backend 目录执行 `./gradlew build`。Windows 下使用 `.\gradlew.bat build`。数据库初始化和服务启动方法见[后端说明](backend/README.md)。

在 frontend 目录执行以下命令。

```sh
pnpm install --frozen-lockfile
pnpm dev
```

开发代理默认连接 127.0.0.1:18086。若后端使用默认端口 8080，在 frontend/.env.development.local 中写入 `SPECFERRY_DEV_SERVER=http://127.0.0.1:8080`，重启开发服务器。

## 验证和构建

在 frontend 目录执行 `pnpm test:unit`、`pnpm build` 和 `pnpm smoke:desktop`。桌面发行流程见[前端说明](frontend/README.md)。

## 可选的本地品牌

默认使用 SpecFerry。要自定义显示名称和图片，可在 frontend/branding.local/ 放置以下三个文件，随后重启开发服务器或重新构建。

- brand.json 包含显示名和唯一的桌面应用 ID，例如 `{"name":"Example","appId":"org.example.workbench"}`。
- logo.svg 是正方形标志，用于导航栏和网页图标。
- icon.ico 是包含 256 像素版本的 Windows 图标。

该目录被 Git 忽略。使用独立品牌分支时，在仓库根目录执行 `git restore --source=origin/branding --worktree -- frontend/branding.local` 可将已获取的品牌文件放入本地构建目录。此操作会覆盖目录下的同名文件。切勿在此存放密钥。品牌仅涉及产品展示和桌面打包，数据格式与 API 保持通用。

本地默认开发和预览端口分别为 5173 和 4173。加载自定义品牌后使用 5273 和 4273，以便两个版本同时运行。
