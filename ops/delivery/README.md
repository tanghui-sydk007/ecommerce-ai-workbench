# 容器交付与部署模板（`ops/delivery`）

本目录保存生产形态容器交付的离线契约校验与操作说明，配套根目录的 [Dockerfile](../../Dockerfile)、[.dockerignore](../../.dockerignore) 与 [compose.prod.yaml](../../compose.prod.yaml)。

## 1. 安全与 12-Factor 约束
- **多阶段非 root 镜像**：`Dockerfile` 分离 `frontend-build`（Node 24.15）、`backend-build`（JDK 21）与 `runtime`（JRE 21 Alpine），最终以固定数字 UID/GID `10001:10001` 运行，兼容只读根文件系统（`read_only: true` + `/tmp` `tmpfs`），并排除 `.local`、原型及验收答案包（`validation/`、`AI运营工作台-验收样例.zip`）。
- **默认 fail-closed**：镜像内绝不预设 `WORKBENCH_AUTH_MODE` 或演示 profile；启动模板默认要求外部显式注入数据库运行账号密码（`WORKBENCH_DB_PASSWORD`）、迁移账号密码（`WORKBENCH_MIGRATION_PASSWORD`）与 Redis 密码（`WORKBENCH_REDIS_PASSWORD`），严禁写入仓库或日志。
- **网络隔离**：`compose.prod.yaml` 将 `postgres` 与 `redis` 隔离在 `internal: true` 的 `backend` 内部网络，不向宿主机暴露数据库或缓存端口；应用 HTTP 端口默认仅绑定 `127.0.0.1:18080`，供前置反向代理（Nginx / Caddy / 云负载均衡）统一终结 TLS。
- **迁移与常驻分离**：`SPRING_FLYWAY_ENABLED` 默认 `false`，仅在受控发布窗口显式开启或由独立迁移任务执行，避免多副本并发启动竞争迁移。

## 2. 本地校验与镜像构建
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

## 3. 健康探针与回滚说明
- **存活探针（Liveness）**：`GET /actuator/health/liveness`（容器 `HEALTHCHECK` 默认检查此探针）。
- **就绪探针（Readiness）**：`GET /actuator/health/readiness`（检查应用与 PostgreSQL 连通性，适合反向代理/K8s 就绪检查）。
- **缓存探针（Cache）**：`GET /actuator/health/cache`（检查 Redis 状态，不影响基础只读就绪）。
- **不可变镜像回滚**：生产始终通过不可变版本号或 `@sha256:...` 摘要指定 `WORKBENCH_IMAGE`；异常时直接切回上一已验证镜像摘要并重启容器，代码侧通过 GitHub Revert PR 回滚（禁止强推）。
