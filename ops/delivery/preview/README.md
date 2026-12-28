# 协作预览换版检查

标准构建、本机成品启动和独立预览组装共用离线检查器。检查器不启动应用，不连接数据库，不执行迁移或回调。预览的交接、附件组件只供独立适配器调用，不进入默认应用和容器。

## 换版前核对

在可信环境分别保存已核准的数据库和回退清单。每行用两个空格隔开小写 SHA-256 摘要与相对路径。不把清单、配置和构建产物放入仓库。清单应来自已审版本，不能在验证时用候选内容覆盖预期值。

- 数据库清单相对于后端资源根目录，覆盖迁移和演示授权脚本。源码、打包后的 JAR 与清单必须一致。出现新脚本时先停下，核对执行顺序、授权范围和回退兼容性。另有独立核准的新清单后，向 `schema` 传入新清单及 `--previous` 旧清单，再检查旧脚本没有被替换或删除。通过仅说明文件一致，不能据此运行迁移或认定旧程序能读新库。
- 回退清单相对于既有安装根目录，覆盖旧启动文件、代码及运行时。把每份子清单的摘要列入父清单。工具自动逐层检查以 `.sha256` 结尾的清单。其他名称的子清单须列在最外层并逐一传入 `--nested`。子项相对于清单所在目录，允许引用同一安装目录内的共享运行时。
- 用实际启动用户在静止、可信的本地副本上检查。对直接执行的程序逐一传入 `--executable` 和相对安装根目录的路径。程序必须列在清单中且可执行。未列出的文件、动态依赖和实际数据库状态仍需单独核对。

使用 Python 3.12、JDK 21。检查器、交付组件测试和成品回归都沿用[项目的 JDK 选择](../../../README.md#run)。优先使用 `.local/dev/java-home` 指定的 JDK，其次是 `JAVA_HOME`，两者均未设置时从 `PATH` 查找 `java` 和 `javac`。在仓库根目录按下列顺序检查，任一步失败就停止，保留旧服务。核对回退入口也须在换版之前完成。

```sh
set -e
python3 -I -B -X utf8 tools/dev.py build
JAR=backend/target/workbench.jar
python3 -I -B ops/delivery/preview/check_release.py schema \
  backend/src/main/resources "$JAR" "$APPROVED_SQL" --previous "$PRIOR_SQL"
# 适配器完成临时目录组装后，发布该目录之前
python3 -I -B ops/delivery/preview/check_release.py preview \
  backend/src/main/resources "$JAR" "$STAGE" "$APPROVED_SQL" --previous "$PRIOR_SQL"
python3 -I -B ops/delivery/preview/check_release.py rollback \
  "$PRIOR_ROOT" "$APPROVED_FILES" --executable "$RELATIVE_JAVA" --executable "$RELATIVE_REDIS"
```

## 迁移清单的范围

1. [标准构建](../../../tools/dev.py)使用 Maven 的 `web` 配置生成可执行 Spring Boot JAR。`build`、`verify` 在复制或构建前检查资源树。源码中的链接、目录联接、特殊文件和不可读目录均停止构建。先把应交付的文件放入普通目录再重建。构建完成后重新核对源码和成品。`run`、`demo` 和 `foundation` 使用 `--skip-build` 也会在连接服务前核对现有包。构建通过只说明输入与成品相符。
2. 组装器先调用 `schema` 对照独立清单，最后调用 `preview`。换版要给两步传相同的新旧清单，无新增时可指向同一份。只使用这一套检查，不能另用文件通配符筛选。`$STAGE/server/workbench.jar` 必须和标准包逐字节相同。预览入口以临时目录为工作目录，使用 `PropertiesLauncher` 和 `-Dloader.path=guests/`，只允许在 `guests/io/github/aiops/workbench/demo/` 放经另行审查的适配器类。检查器限定目录和文件类型，无法证明这些类的业务行为。
3. [离线读取器](./MigrationInventory.java)使用包内已核对摘要的 Spring Boot 4.2.1 加载器和 Flyway 12.11.0 核心及 PostgreSQL 模块。分别解析默认的 `classpath:db/migration` 和 [演示入口](../../../tools/demo.py)另加 `classpath:demo` 的集合。按 Boot 资源地址读取文件，用 Flyway 识别版本迁移和 SQL 回调，再比对路径和 SHA-256。扩展名不区分大小写，实际文件名保留大小写。无法识别、重复版本、可重复迁移及脚本附加配置均停止。升级加载器或解析库时须复核实现、更新摘要并重跑成品对照。

只有与源码和清单相符的 `BOOT-INF/classes/` 资源可以通过。外层 JAR 根目录和 `BOOT-INF/lib/` 下每个依赖都是独立来源。若它们在上述目录带入 SQL，即便同名同内容也停止换版。依赖无法检查时同样停止。其他目录的 SQL 不属于这两处加载范围。

不支持散装类目录替代标准包、手工重排依赖、缺少资源目录项或额外配置覆盖。预览进程须保持自动迁移关闭。交付前另核启动参数、环境、挂载和经审查的适配器代码，确认没有改变加载范围。任何一项无法确认即停止。文件一致无法证明数据库历史、乱序升级或旧程序回读兼容。

## 启动前检查

基础配置 `application.properties` 必须声明且仅声明一次 `spring.flyway.placeholders.runtimeRole=${spring.datasource.username}`。注释、空值、其他绑定及仅在演示配置声明均不满足要求。`application-demo.properties` 可另设 `spring.flyway.out-of-order=true`。检查器支持本项目的单行属性格式，键值以 `=` 或 `:` 分隔。转义、续行、多文档和无法确认的覆盖配置均停止。先核对源码，再核对包内配置和 Boot 实际加载的属性。

标准入口由[服务连接设置](../../../tools/services.py)提供目标库、应用身份和迁移身份。基础和演示配置中的 `spring.datasource.*` 只允许[项目现用的四项超时](../../../backend/src/main/resources/application.properties)，包括连接、校验以及 PostgreSQL 驱动的连接和套接字超时。源码预检和离线读取器共用允许的键名，配置文件不能另选数据源或登录身份。

项目由 Flyway 管理迁移。Spring 的独立 SQL 初始化和 Hikari 连接池建连时执行的 SQL 都不受 Flyway 开关控制。排除自动配置也可能导致应用就绪却没有运行迁移。因此源码和成品均不支持 `spring.sql.init.*`、`spring.datasource.hikari.connection-init-sql` 或 `spring.autoconfigure.exclude`。

每次启动 Java 应用前都检查实际工作目录。`application` 和 `application-<环境>` 的 `.properties`、`.xml`、`.yml`、`.yaml` 文件（如 `application-demo.xml`），以及 `config/`、`loader.properties` 和 `flyway.conf` 可能覆盖包内设置。发现后应停止，核对来源并重新验证。正常成品可改名为 `application.jar`，同目录可以有 `application.log`。

| 启动入口 | 检查的工作目录 |
| --- | --- |
| `tools/dev.py` 的 `run`、`demo`、`foundation`、`dev` 和 `validation/case_corrections.py` | 项目根目录 |
| `verify` 的 Maven 集成测试 | 隔离副本的 `backend/` |
| `verify` 的成品验收和其他通过 `smoke.running` 启动的浏览器验收 | 实际 JAR 所在目录，每次启动前重查 |
| 独立适配器的 `preview` 核对 | 预览组装目录 `$STAGE` |

### 增量编译与成品复用

`setup` 和 `dev` 核对编译前后的迁移清单、`backend/target/classes` 中的脚本及两份配置，并检查 Maven 提供的运行时依赖。增量目录与标准包使用同一套 Flyway 解析规则。`dev` 在准备服务前和启动应用前都要核对。切换分支后若编译目录残留旧脚本，先在该副本运行 `python3 -I -B -X utf8 tools/dev.py build` 干净重建，再重试。

普通复用始终核对当前源码。只有浏览器历史对照使用 `python3 -I -B -X utf8 validation/display.py --baseline --jar 路径`。在独立副本检出 #31 合入提交 `414731103ab3dc1fda469b84e92cb3edb2ff16a4`，用该版 `tools/dev.py build` 生成成品，把路径传给当前版脚本。

历史对照固定核对该版本的两份配置和 19 份 SQL。按资源相对路径排序，每行写文件的小写 SHA-256、两个空格、路径和 LF，再对全部行计算 SHA-256。这个摘要只确认配置与脚本，不能证明整包来源。仍须核对包结构、依赖、实际解析结果与工作目录。

## 适配器接入点

将 `PreviewContinuity.java` 单独编入预览适配器。适配器仍负责校验代理来源、访问权限、有效期和工作区归属。

1. 在可信代理替换转发头后调用 `Routes.accepts`。仅允许配置的两个域名，写入必须来自当前域名。保留旧链接和浏览器原有的主机专属标识。新域名不能自动取得旧域名下的草稿。
2. 从同一持久库读取完整的已绑定空间，先用 `restore` 校验快照，再整体启用。标识须不可变且按值比较，例如规范化的字符串。不要直接用按引用比较的 `byte[]` 作键。按原空间编号恢复，不能按查询顺序分配。过期标识不能复用，新分配仍由原持久化层负责。
3. 每次下载先向业务端确认该用户对该附件的权限。把状态和获准原件传给 `attachment`，缓存来源仅限已校验的本地副本。拒绝时不读缓存，缺失或不一致时返回获准原件。调用方须把空结果按原失败状态处理。
4. 适配器负责捕获可选缓存的读取错误，缺失时提供 `null`。组件不会吞掉读取函数抛出的异常。返回值引用获准原件或命中的缓存数组。发送完成前须保证内容稳定，共用缓存只读。异步发送或复用缓冲区的调用方须先取得独立副本。

在隔离环境用同一浏览器执行旧版保存与转交、候选版接手并再保存、切回旧版回读。另用独立浏览器检查隔离。核对办理人、最后保存的版本、交接记录、附件内容和拒绝路径。回退只切回经核对的程序，保留兼容的持久状态。

## 离线回归

在仓库根运行 `python3 -I -B -X utf8 -m unittest discover -s ops/delivery -v`。没有 JDK 时本地跳过组件 Java 用例，GitHub Actions 则报错。小型 ZIP 样例仅覆盖文件比较。

`build` 完成后用 `python3 -I -B -X utf8 ops/delivery/preview/test_package.py -v` 验证正常成品、临时组装目录和成品反例。测试清单只供合成对照。常规 `verify` 会用它自己的成品自动执行这组离线回归。完整 `verify` 另含一次性数据库集成测试，仅核对文件时不要运行。
