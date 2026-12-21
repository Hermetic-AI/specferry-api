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

默认使用 SpecFerry。品牌配置与源码分离：前端只读取 frontend/branding.local/（已被 Git 忽略），换一份目录就得到另一套外观，数据格式与 API 保持通用。修改后重启开发服务器或重新构建。

brand.json 的字段：

- `name`（必填）：产品短名，用作桌面应用名、安装包文件名和关于对话框，例如 `Example`。
- `appId`（必填）：桌面应用唯一标识，例如 `org.example.workbench`。
- `fullName`：界面显示用的全名，出现在窗口标题、导航栏、登录页和分享页；未设置时显示 `name`。
- `slogan`：登录页主标语；未设置时显示「欢迎使用 + 全名」。默认构建固定为「让 API 协作更简单」。
- `sloganNote`：登录页标语下方的副标题，可选。
- `copyright`：登录页页脚的公司版权文字，可选。
- `theme.primary`：主色（`#RRGGBB`），用于主按钮、激活态、链接和左侧活动栏，并自动推导浅色底和深色主题的配色；过浅的主色会被压暗以保证白字可读。
- `theme.accent`：点缀色（`#RRGGBB`），用于活动栏指示条和登录页强调字。

例如 `{"name":"Example","fullName":"示例接口平台","appId":"org.example.workbench","theme":{"primary":"#0f766e"}}`。

同目录下的图片，除 `logo.svg` 和 `icon.ico` 外均可省略：

- `logo.svg`：方形标志，用于导航栏和网页图标。
- `logo-light.svg`：深色背景上的标志，用于活动栏和深色主题；缺省时复用 `logo.svg`。
- `logo-lockup.svg`：「标志 + 文字」组合标，用于登录页；缺省时登录页显示方形标志。
- `logo-lockup-light.svg`：深色主题下的组合标；缺省时复用 `logo-lockup.svg`。
- `login.webp`：登录页背景图；缺省时不显示默认场景，改为品牌色光斑渐变，并叠加标志大水印。
- `icon.ico`：包含 256 像素版本的 Windows 图标。只有矢量标志时，在 frontend 下执行 `pnpm brand:icon` 由 `logo.svg` 生成。

标志类图片接受 `.svg` 或 `.png`，登录背景图另接受 `.webp` 和 `.jpg`。

该目录被 Git 忽略。使用独立品牌分支时，在仓库根目录执行 `git restore --source=origin/branding --worktree -- frontend/branding.local` 可将已获取的品牌文件放入本地构建目录。此操作会覆盖目录下的同名文件。切勿在此存放密钥。

本地默认开发和预览端口分别为 5173 和 4173。加载自定义品牌后使用 5273 和 4273，以便两个版本同时运行。
