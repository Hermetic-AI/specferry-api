# deploy

单机部署的最小集合：镜像、Compose、secrets 约定。完整流程见 docs/04 §4。

| 文件 | 用途 |
|---|---|
| `Dockerfile` | 运行镜像，只带 JRE 17、应用与健康探针 |
| `Dockerfile.dockerignore` | 把构建上下文限制为应用 jar 与两个脚本 |
| `compose.yaml` | MySQL 8.4 + 应用，应用端口只映射到主机回环 |
| `.env.example` | `.env` 模板，只放镜像与域名 |
| `bin/healthcheck` | 容器内探针，访问 `/actuator/health/readiness` |
| `bin/admin` | 容器内管理命令入口 |
| `secrets/README.md` | 三个密钥文件的生成与用途 |

## 首次启动

在仓库根目录构建应用与镜像：

```sh
./gradlew :apps:server:bootJar
docker build -f deploy/Dockerfile -t specferry/server:0.1.0-SNAPSHOT .
```

在 `deploy/` 下准备配置：

```sh
cp .env.example .env            # 按环境修改镜像与域名
# 按 secrets/README.md 生成 db_password、db_root、master_key
```

启动并检查：

```sh
docker compose config --quiet
docker compose up -d --wait
docker compose ps
docker compose logs --tail 100 app
```

验证：

```sh
curl http://127.0.0.1:8080/actuator/health/readiness
curl http://127.0.0.1:8080/api/v1/meta
```

## 拓扑

```
浏览器 HTTPS → 主机 Nginx / Caddy → 127.0.0.1:8080
                                   ├─ 工作台、API 与站点鉴权
                                   └─ MySQL 8.4（仅容器网络内可达，无宿主机端口）
```

反向代理需要为工作台与文档域名分别配置 Host 路由，为协作 SSE 关闭缓冲。应用只有在 `SPECFERRY_FORWARD_HEADERS_STRATEGY=native`（Compose 已设置）时才信任转发头。

### 反向代理与请求体限制（P1-07/P1-11）

- TLS 在主机反向代理终止；转发到应用时必须传递 `X-Forwarded-Proto`、`X-Forwarded-For` 与 `X-Forwarded-Host`，否则 Secure Cookie/登录限速来源 IP 会失真。
- 反向代理层原始请求体上限应与应用两层限制配合：应用 `RequestSizeLimitFilter` 对 `Content-Length > 2 × max-import-bytes`（默认 20 MiB）直接返回 413，服务层再按 10 MiB 文档/2000 变更条/1 MiB 单对象精确校验。Nginx 示例：

```nginx
client_max_body_size 25m;
proxy_set_header X-Forwarded-Proto $scheme;
proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
proxy_set_header X-Forwarded-Host $host;
proxy_read_timeout 120s;
```

- 浏览器验收需覆盖：HTTPS 下登录 Cookie 带 `Secure`、CSRF 双提交、登录后 sessionId 轮换、旧 Cookie 登出后 401、空闲/绝对超时后 401、角色降级/移除后已有会话 401，以及 `413/422/409` 错误响应为 `application/json;charset=UTF-8`。

## 容器约束

Compose 中的应用容器：非 root（uid 10001）、根文件系统只读、`/tmp` 为 256 MiB tmpfs、丢弃全部 capability、`no-new-privileges`。可写目录只有 `/data` 卷，临时大文件走 `/data/tmp`。

密钥以文件挂载：数据库密码与主密钥经 `SPRING_CONFIG_IMPORT=configtree:/run/secrets/` 注入，不出现在环境变量和 `docker inspect` 的环境段中。

## 尚未提供

以下属于后续工单，当前目录里没有对应脚本：

- `admin bootstrap`（首次安装生成引导码）：命令入口已就位，执行会提示尚未实现。
- 一次性迁移服务与独立 DML 账号：当前为试点简化方式，应用启动时自动迁移。
- 备份与异机恢复脚本：目标与一致性要求见 docs/04 §5。
- 固定 digest 的生产镜像引用。

## 升级与回滚

原则见 docs/04 §4.2：迁移先加列或新表、兼容读写，再在后续版本清理旧列；升级前记录镜像摘要、迁移号与可恢复备份；不兼容时按同一时点恢复数据库、附件、配置和密钥，不在原卷上覆盖。
