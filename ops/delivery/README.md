# 容器交付与部署模板（`ops/delivery`）

本目录保存生产形态容器交付的离线契约校验与操作说明，配套根目录的 [Dockerfile](../../Dockerfile)、[.dockerignore](../../.dockerignore) 与 [compose.prod.yaml](../../compose.prod.yaml)。

## 1. 安全与 12-Factor 约束
- **多阶段非 root 镜像**：`Dockerfile` 分离 `frontend-build`（Node 24.15）、`backend-build`（JDK 21）与 `runtime`（JRE 21 Alpine），`/app`（`0555`）与 `/app/workbench.jar`（`0444`）由 `root:root` 拥有、以固定数字 UID/GID `10001:10001` 运行，兼容只读根文件系统（`read_only: true` + `/tmp` `tmpfs`），并排除 `.local`、`local-only`、`review/`、`dist-release/`、嵌套 `**/*.env*`、私钥文件及验收答案包（`validation/`、`AI运营工作台-验收样例.zip`）。
- **默认 fail-closed**：镜像内绝不预设 `WORKBENCH_AUTH_MODE` 或演示 profile；启动模板强制外部注入运行账号密码（`WORKBENCH_DB_PASSWORD`）、迁移账号密码（`WORKBENCH_MIGRATION_PASSWORD`）与 Redis 密码（`WORKBENCH_REDIS_PASSWORD`），严禁写入仓库或日志。
- **常驻与迁移凭据物理分离**：`compose.prod.yaml` 中常驻 `app` 固定 `SPRING_FLYWAY_ENABLED: "false"` 且**不注入** `WORKBENCH_MIGRATION_PASSWORD`；数据库迁移通过一次性 `--profile migrate` 任务显式执行，避免常驻进程持有高权迁移口令或多副本并发竞争迁移。
- **网络隔离与非 root Redis**：`postgres` 与 `redis` 隔离在 `internal: true` 的 `backend` 内部网络，零宿主机端口暴露；`redis` 直接以 `999:1000` 运行并挂载同属主 `/data` `tmpfs`，在 `cap_drop: [ALL]` 下跳过 `chown`/`su-exec` 直接启动；应用 HTTP 端口默认仅绑定 `127.0.0.1:18080`，供前置反向代理（Nginx / Caddy / 云负载均衡）终结 TLS。

## 2. 本地校验、迁移与镜像构建
- 运行交付契约离线单测（无需 Docker 或联网）：
  ```sh
  python3 -I -B -X utf8 -m unittest discover -s ops/delivery -v
  ```
- 在具备完整依赖下载能力的环境本地构建容器镜像：
  ```sh
  docker build \
    --build-arg APP_VERSION=0.1.0-local \
    --build-arg VCS_REF="$(git rev-parse --short HEAD)" \
    --build-arg BUILD_DATE="$(date -u +%Y-%m-%dT%H:%M:%SZ)" \
    -t ecommerce-ai-workbench:local .
  ```
- 日常 `docker build .` 仍从源码打包。[发布工作流](../../.github/workflows/release.yml) 只构建一次。如需在本机导出同一份验收成品，在仓库根目录使用新目录执行以下命令。
  ```sh
  mkdir dist-release
  python3 -I -B -X utf8 tools/dev.py verify --export-jar dist-release/workbench-local.jar \
    --export-sha256 dist-release/verified.sha256
  ```
  单测覆盖率在集成测试写入覆盖率数据前检查。完整集成、成品检查和临时服务清理通过后才导出，已有目标文件或 `--external` 模式会被拒绝。
  `--export-sha256` 让验收进程把已核对的摘要写入独立文件，内容为 64 个小写十六进制字符，无换行。发布流程仅在命令成功后读取该值，先核对导出的 JAR，再用同一摘要生成附件清单、校验镜像内的 `/app/workbench.jar`，并在发布前复核附件。摘要缺失、格式错误或文件不符时立即停止。重试时使用全新的空目录，勿沿用失败产物。
  发布时 Buildx 将 `frontend-build` 和 `backend-build` 两个命名上下文都指向仅含这份 JAR 的目录，复用同一 Dockerfile 的运行阶段。
- 在受控发布窗口执行一次性数据库迁移（仅此任务持有 `WORKBENCH_MIGRATION_PASSWORD`）：
  ```sh
  docker compose -f compose.prod.yaml --profile migrate run --rm migrate
  ```

## 3. 健康探针与回滚说明
- **存活探针（Liveness）**：`GET /actuator/health/liveness`（容器 `HEALTHCHECK` 默认检查此探针）。
- **就绪探针（Readiness）**：`GET /actuator/health/readiness`（检查应用与 PostgreSQL 连通性，适合反向代理/K8s 就绪检查）。
- **缓存探针（Cache）**：`GET /actuator/health/cache`（检查 Redis 状态，不影响基础只读就绪）。
- **不可变镜像回滚**：生产始终通过不可变版本号或 `@sha256:...` 摘要指定 `WORKBENCH_IMAGE`；异常时直接切回上一已验证镜像摘要并重启容器，代码侧通过 GitHub Revert PR 回滚（禁止强推）。
