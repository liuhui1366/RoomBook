# RoomBook · 会议室预约服务

RoomBook 是基于 **Java 17、Spring Boot、MySQL 8 和 JDBC** 的中文 AI 会议室预约服务。模型将员工描述转换为人数、设备和时间条件，Java 查询实时空闲、计算替代时段，并在员工确认后用数据库事务提交预约和确认回执。

### 一条命令体验冲突推荐与确认恢复

安装 Docker 并启动引擎，在项目根目录运行：

```sh
docker compose run --build --rm demo
```

脚本注册两名临时员工。第一名查找“14 点、10 人、带摄像头”的房间，另一名先订走它。首次确认返回 HTTP 409 和 14:30 的候选。员工选择新时段后，脚本丢弃成功响应体，从日程读取预约编号，再重发确认请求，核对回执编号相同、日程仅有一笔，最后取消演示预约。若断言失败，命令返回非零。

演示通过固定的工具调用样例免密钥重放中文输入，实际运行 Spring Boot、Flyway 和 MySQL。首次运行需要下载镜像和 Maven 依赖。服务监听本机 18080 端口；结束后运行 `docker compose down`。另见[真实中文模型评测、失败样例与逐题结果](docs/ai-eval/README.md)。

真实 MySQL 集成测试验证了 **6 个并发请求抢同一时段时仅 1 笔预约成功**，以及改期冲突后原预约和时段仍然保留。[查看集成测试](platform/src/test/java/rooms/MySqlBookingTest.java)

员工可以在实例 A 登录和创建预约草稿，在实例 B 继续对话或确认。两个实例同时确认同一方案时返回相同的预约编号，数据库只写入一笔预约。双实例测试还会强制停止 A，检查 B 和重启后的 A 能否继续处理停机前的草稿。[查看双实例测试](platform/src/test/java/rooms/CrossInstanceBookingTest.java)

服务默认监听 `127.0.0.1:8080`，预约时间按 Asia/Shanghai 解释。项目也提供 Java 8 + Derby 入口，两个版本共用预约业务规则、HTTP 路径和响应格式。

## Spring Boot + MySQL

需要 JDK 17、Maven 3.6.3+ 和 MySQL 8。使用管理员账号执行以下 SQL，先替换示例密码。

```sql
CREATE DATABASE roombook CHARACTER SET utf8mb4;
CREATE USER 'roombook'@'localhost' IDENTIFIED BY '<your_password>';
GRANT ALL PRIVILEGES ON roombook.* TO 'roombook'@'localhost';
```

从项目根目录运行。PowerShell 会提示输入数据库密码。

```powershell
$dbCredential = Get-Credential -UserName roombook -Message '输入 RoomBook 的 MySQL 密码'
$env:ROOMBOOK_MYSQL_USER = $dbCredential.UserName
$env:ROOMBOOK_MYSQL_PASSWORD = $dbCredential.GetNetworkCredential().Password
$env:ROOMBOOK_MYSQL_URL = 'jdbc:mysql://127.0.0.1:3306/roombook'
mvn -f platform/pom.xml package
java -jar platform/target/roombook-platform-2.0.0.jar
```

首次启动时，Flyway 创建 InnoDB 表并初始化三间示例会议室。HikariCP 提供 JDBC 连接，现有事务代码负责提交和回滚。MySQL 使用 `READ COMMITTED`，预约和维护通过房间行锁协调写入，时段复合主键防止同一房间重复占用。

默认地址是 `http://127.0.0.1:8080`。可用 `ROOMBOOK_PORT` 修改端口，首次启动时可通过 `ROOMBOOK_ADMIN_PASSWORD` 初始化管理员。在另一个终端运行 `python demo-booking.py`，可验证员工注册、预约、查询日程和取消。MySQL 使用独立数据库，已有 Derby 数据可继续用下文的原版入口访问。

如果 Windows 上的 JDK 报 `Unable to establish loopback connection`，可用 `-Djava.io.tmpdir` 和 `-Djdk.net.unixdomain.tmpdir` 将 JVM 临时目录指向一个已存在的短路径目录。

### AI 预约助手

启动 Spring Boot 前，在服务进程环境中设置百炼北京地域的 `DASHSCOPE_API_KEY`，然后打开 `http://127.0.0.1:8080/assistant`，使用已有员工账号登录。默认模型为 `qwen-plus`，可通过 `ROOMBOOK_AI_MODEL` 和 `ROOMBOOK_AI_ENDPOINT` 配置兼容工具调用的模型和完整 chat/completions URL。密钥仅在服务端使用。会议需求、近期对话和业务时间会发送给配置的模型提供方。

输入“明天下午找个有投影的会议室，六个人，开一小时”，追问时回复“两点”，也可以继续输入“改成八个人”。页面显示查询条件和数据库中的可用房间。点击房间按钮确认后才会写入预约。若房间被抢订，助手刷新候选并要求重新选择。

以下接口均使用员工的 Bearer 登录令牌，业务结果在响应的 `data` 中。POST 请求使用 JSON。

| 接口 | 请求和返回 |
| --- | --- |
| `POST /api/assistant/messages` | 传 `message`。追问时附带最新 `draftId`。原时段有房返回 `CHOICES`，替代时段返回 `ALTERNATIVES`，条件缺失或无匹配分别返回 `CLARIFY` 或 `EMPTY`。 |
| `POST /api/assistant/confirm` | 传 `draftId` 和整数 `room`。选择替代时段时同时传候选的 `start`（HH:mm）。成功返回 `BOOKED` 和 `bookingId`。方案被抢订时返回 HTTP 409 和更新后的草稿。 |
| `GET /api/assistant/drafts` | 返回本人最近 10 份有效且未确认的草稿，包含编号、最近一次需求、查询条件和到期时间 `expiresAt`（Unix 毫秒）。没有可恢复的草稿时返回空数组。 |
| `GET /api/assistant/drafts/{id}` | 返回原候选方案 `offer` 和近期对话 `dialogue`。已确认的本人草稿在有效期内返回 HTTP 409。过期、已替换及其他员工的草稿返回 HTTP 404。 |

例如输入“明天下午两点，8 人开一小时，要投影，最多晚半小时”。原时段满时，助手在当天允许的范围内按半小时搜索，保留人数、设备和时长要求。最多返回三个替代方案，优先选择与原时间偏差最小的，其次选择容量最接近人数的。没有说明能否调整时，助手会询问可提前或推迟多久。

#### 找回未确认的预约

刷新原标签页后，用同一账号登录，页面会自动恢复刚才的对话、查询条件和候选房间。在新浏览器登录时，点击“找回草稿”，按需求和会议时间选择要继续的那一份。点击“新建预约”可以先处理另一场会议，两份草稿各自保留到原定的到期时间。

找回操作只读取已保存的结果。员工点击候选房间后，服务才重新检查空闲并提交预约。如果原房间已被抢订，页面展示更新后的选项，由员工重新选择。如果此前已有一次确认尚未收到响应，原标签页会优先显示“重试上次确认”。

预约草稿在 MySQL 中按员工保存，每轮有效期 10 分钟。连接同一数据库的实例可以读取上一轮条件、近期对话和原候选。追问成功后，新草稿替换旧草稿。如果员工同时修改和确认同一草稿，先提交的操作生效。比如确认先提交，稍后返回的模型结果会收到 `ALREADY_BOOKED`，员工已有的预约继续有效。

确认时，草稿状态、预约、占用时段、通知和回执在同一个事务中提交。任何一步失败都会回滚。成功回执记录首次选择的房间、日期、时段、人数、设备及预约编号。此后即使草稿过期、服务重启或预约后来改期，同一员工重发原确认请求也会收到首次提交的回执。当前预约状态可在“我的预约”查看。

如果点击确认后断网，回到原浏览器标签页，用同一账号点击“重试上次确认”。页面会重发此前选择的方案。若首次请求尚未提交且草稿仍有效，这次重试会完成预约。其他员工查询该草稿返回 HTTP 404。使用已确认的草稿改选房间或时段返回 HTTP 409 和 `ALREADY_BOOKED`。页面把待重试的请求保存在当前标签页的 `sessionStorage` 中。

从 V4 或更早版本升级时，先将提供预约接口的实例都切换到新版。旧版登录令牌和未确认草稿只保存在原进程内，员工需要重新登录并重新发起未确认的需求。已由 V4 写入的确认回执可在重新登录后继续重试。V5 已保存的有效草稿可直接找回。每次登录的有效期为 8 小时，任一实例注销都会即时撤销该令牌。数据库仅保存令牌的 SHA-256 摘要。

`mvn -f platform/pom.xml verify` 使用模拟模型 HTTP 响应测试工具调用和预约流程。真实中文评测需显式设置 `ROOMBOOK_AI_LIVE_EVAL=1` 和模型密钥，再运行 `mvn -f platform/pom.xml -Dtest=BookingLanguageEvalTest test`。两组评测共发起七次请求，覆盖相对日期、多轮追问、弹性预约范围和报表条件提取。

#### 中文需求理解基准

[开发集](platform/src/test/resources/ai-eval/dev.jsonl) 有 40 条，[独立验证集](platform/src/test/resources/ai-eval/holdout.jsonl) 有 10 条。每条包含用户原话和预期工具参数；多轮样例附带已知的上一轮条件，歧义样例标明需要追问的内容。固定上海业务时间为 2026-11-26 10:00。预约样例使用独立内存数据库，`full` 标记模拟无房；报表样例用 `focusRoom` 表示上一轮能唯一确定的会议室。

普通 `mvn -f platform/pom.xml verify` 会检查标签能否触发预期的业务分支，并用故意放宽约束的输出校验评分器。这一步无需模型密钥。要测模型本身，在已配置 `DASHSCOPE_API_KEY` 的 PowerShell 会话中运行：

```powershell
$env:ROOMBOOK_AI_LIVE_EVAL = "1"
$env:ROOMBOOK_AI_EVAL_SPLIT = "dev"
mvn -f platform/pom.xml "-Dtest=ChineseAssistantEvalTest#evaluateConfiguredModel" test
```

开发集每次调用模型 40 次。对比提示词前后效果时，保持模型、数据和业务时间一致，记录对应代码版本。确定提示词后，将 `ROOMBOOK_AI_EVAL_SPLIT` 改为 `holdout` 再执行同一命令，独立验证会调用模型 10 次。每条多轮样例从给定的上轮条件开始，因此这里测量的是当前一轮的理解质量。

每次实测都会在 `platform/target/ai-eval/` 写入新的 JSON 报告，记录模型、运行时间、数据集摘要、逐题预期与实际参数、追问、放宽字段和错误码。报告中的指标含义如下。

| 指标 | 计算方式 |
| --- | --- |
| 整条需求解析正确率 | 所有工具参数匹配且通过业务校验的题数 ÷ 本次总题数。设备按集合比较，报表排序、数量等按服务默认值比较。 |
| 应追问时的追问率 | 正确询问全部缺失信息的题数 ÷ 标注为应追问的题数。另列无需追问却被追问的题数。 |
| 硬性条件错误放宽次数 | 按预约样例计数，检查遗漏必需设备、人数或时长被调小、日期被换、允许的开始时间越界。同一题放宽多项只计一次，报告保留所有命中字段。缺失必填信息而进入追问路径，由前两项指标反映。 |

模型调用或业务校验出错会计入失败，报告写出后测试返回失败。正常返回但理解错误的案例会保存在报告中，便于比较两个版本的表现。

### AI 管理员报表问答

启动同一 Spring Boot 服务后，用管理员账号打开 [报表问答](http://127.0.0.1:8080/assistant/reports)。可以从“上周使用率最高的是哪间会议室？”开始，再问“它比上上周高了多少个百分点？”。如果首位并列，助手会请你指定房间。也可以直接问“上个月周几最忙？”或“上个月最忙的三个半小时时段是什么？”。

| 问题 | 页面上的核对依据 |
| --- | --- |
| 使用率排名 | 每间房在所选期间的已订分钟、可用分钟和使用率。无可用时段的房间单独列出。 |
| 两期比较 | 同一房间的基期与目标期分列两行。差值为目标期使用率减去基期使用率，单位为百分点。任一期无可用分钟时，差值为空。 |
| 热门星期或半小时 | 按星期或“星期＋半小时”汇总所有房间的占用次数。两间房在同一半小时均有预约，计为两个房间半小时。 |

接口 `POST /api/admin/assistant/reports` 接受 Bearer 令牌和 JSON 请求体，例如 `{"message":"上周哪间会议室使用率最高？"}`。追问时附上上一轮的 `data.conversationId`。对话保存在服务内存中，按管理员隔离，每轮可追问 15 分钟。每期最多 366 天，起止日期均计入统计。

模型接收本轮问题、上海业务日期和上一轮查询条件。Java 在权限校验后调用模型，随后从数据库计算并返回报表。两期比较使用同一事务快照。跨周、跨月的使用率均以全期已订分钟除以全期可用分钟，显示时保留两位小数。

### 候补通知

员工登录预约助手后，可以在“我的候补”中手动指定日期、开始时间、时长、人数、设备，并选择一个房间或任意符合条件的会议室。助手找不到原时段的空房时，也可以直接点“候补原时段”。手动候补无需模型密钥。

订阅时立即匹配，之后后台任务每轮结束 15 秒后再检查。取消、改期等操作提交后，只有整段时间连续可用、人数和设备均满足且处于开放时段，系统才发出站内提醒。提醒不占座，员工点击确认后才创建预约。多人同时确认同一时段时，抢到的一方获得预约编号，其他人继续候补。列表会自动刷新，也可手动刷新；到达开始时间后停止候补。

| 接口 | 用法 |
| --- | --- |
| `POST /api/waitlist` | 表单传 `date`、`start`、`end`、`attendees`，可选 `equipment` 和 `room`。重复订阅相同条件返回同一编号。 |
| `GET /api/waitlist` | 查看本人的候补和匹配房间，状态为 `WAITING`、`NOTIFIED` 或 `BOOKED`。 |
| `POST /api/waitlist/cancel` | 传 `id` 取消本人的订阅。移除已确认的候补记录不影响已有预约。 |
| `POST /api/waitlist/confirm` | 传 `id` 与当前提醒的 `room`。成功返回预约编号；原房间已不可用时返回 HTTP 409 和 `WAITLIST_REARMED`。 |
| `GET /api/notifications` | 候补站内信类型为 `WAITLIST_AVAILABLE`，`waitlistId` 对应订阅编号。 |

### MySQL 集成测试

准备一个空的测试库（例如 `roombook_test`），将库权限授予上面配置的数据库账号。用独立的测试库运行以下命令。

```powershell
$env:ROOMBOOK_MYSQL_TEST_URL = 'jdbc:mysql://127.0.0.1:3306/roombook_test'
mvn -f platform/pom.xml verify
```

测试启动实际的 Spring MVC HTTP 服务与 MySQL 连接，验证多个请求抢同一时段只有一笔预约写入、改期冲突回滚、取消释放时段。未设置 `ROOMBOOK_MYSQL_TEST_URL` 时跳过这组集成测试。

沿用上述测试库及账号配置，可单独运行双实例验证。测试启动两个独立的 Java 进程，自动分配 HTTP 端口，使用本地模拟模型，无需模型密钥。

```powershell
mvn -f platform/pom.xml "-Dtest=CrossInstanceBookingTest" test
```

测试通过 HTTP 在 A 登录，跨实例追问并确认，核对 MySQL 中预约、回执和预约成功通知各一条。强制停止 A 后，B 可以从最近草稿列表重新打开未确认的预约。重启后的 A 也能读取并确认剩下的草稿。断言还覆盖其他员工无法读取草稿、过期草稿不能确认、在 B 注销后 A 拒绝原令牌。

### 浏览器回归测试

在项目根目录启动演示服务，用 Playwright 运行真实浏览器。脚本创建两名临时员工，检查同一标签页切换账号、刷新后恢复正确草稿、另一浏览器找回草稿，以及房间被抢订后改选时段。它还会让一次确认成功的响应在返回页面前丢失，然后验证手动重试得到同一预约编号，另一份正在处理的草稿仍可继续。[浏览器测试脚本](test/browser/draft_recovery.py)

```sh
docker compose up --build -d app
python -m pip install playwright
python -m playwright install chromium
python test/browser/draft_recovery.py
docker compose down
```

## Derby 版快速开始

在项目根目录使用 JDK 8 或 11 和 Maven 3.6.3+（3.x）运行以下命令。生成的 JAR 已包含 Derby 驱动。

```sh
mvn verify
java -jar target/roombook-2.0.0.jar
```

服务启动后，在另一个终端进入项目目录，用 Python 3 运行 `python demo-booking.py`（部分系统命令为 `python3`）。脚本会注册演示员工，预约次日 10:00 的空闲会议室，从员工日程核对预约编号，然后取消预约并释放时段。按 Ctrl+C 停止服务。

## 构建与回归测试

在项目根目录使用完整 JDK（Java 8 或 11）和 Maven 3.6.3 或更新的 Maven 3，执行 `mvn verify`。首次构建从 Maven Central 下载 Derby 和测试依赖，生成 `target/roombook-2.0.0.jar`。JUnit 按业务场景分别报告领域测试，并运行 HTTP 接口和报表测试。详细结果在 `target/surefire-reports/`。例如，要单独复查改期后被旧扫描结果误判爽约的场景，可执行 `mvn "-Dtest=DomainSuite#staleScanPreservesRescheduledBooking" test`。

## 启动（Windows PowerShell）

需要 JDK 8、PATH 中的 javac 和 Derby JDBC 驱动。脚本默认读取 JDK 的 db/lib/derby.jar，也可以用环境变量 DERBY_JAR 指向兼容 Java 8 的 derby.jar。

~~~powershell
powershell -ExecutionPolicy Bypass -File .\run.ps1 -Test

# 首次创建 admin 时输入 10–128 位密码。已有 admin 时以数据库中的密码为准。
$adminCredential = Get-Credential -UserName admin -Message '设置或输入 RoomBook 管理员密码'
$env:ROOMBOOK_ADMIN_PASSWORD = $adminCredential.GetNetworkCredential().Password
powershell -ExecutionPolicy Bypass -File .\run.ps1
~~~

Ctrl+C 停止服务。可用 -Port 8090 更换端口。管理员初始化是可选的，未初始化时员工仍可注册并使用预约接口。账号、房间、预约与审计记录保存在 data/meeting。密码采用随机盐和 PBKDF2-HMAC-SHA256（210000 次迭代）。登录令牌有效期 8 小时，重启后可继续使用，注销后立即失效。测试使用独立的内存数据库。

## 演示一次员工预约

在另一个 PowerShell 窗口执行。用户名为 3–40 位英文字母、数字或下划线，忽略大小写，admin 为保留名。注册只创建员工账号。

~~~powershell
$employee = Get-Credential -UserName alice -Message '输入员工用户名与密码（10–128 位）'
.\demo-booking.ps1 -Credential $employee -Register
~~~

首次运行加 `-Register`，已有账号直接运行脚本即可。脚本通过 `data.token` 登录，按 6 人查询并提交 `attendees=6`，验证改期后取消演示预约。

创建预约时由服务从登录会话确定预约人。将必需设备随创建表单提交后，服务会保存设备要求，换房时再次检查。搜索支持设备白板 whiteboard、投影仪 projector 和摄像头 camera。多个条件用逗号分隔，必须全部满足。人数 people 是搜索条件，默认为 1。

## 演示维护与停用

为房间设置维护窗口或停用前，管理员可以先查看当天日程。若存在受影响的预约，接口返回 HTTP 409，conflicts 数组包含预约编号、预约人、日期和起止分钟（从午夜起算）。管理员协调改期后可重试。

~~~powershell
$base = 'http://127.0.0.1:8080'
$day = (Get-Date).AddDays(1).ToString('yyyy-MM-dd')
$admin = Get-Credential -UserName admin -Message '输入初始化时设置的密码'
$auth = Invoke-RestMethod "$base/login" -Method Post -Body @{username='admin'; password=$admin.GetNetworkCredential().Password}
$ah = @{ Authorization="Bearer $($auth.data.token)" }
$block = Invoke-RestMethod "$base/admin/maintenance" -Method Post -Headers $ah -Body @{room=3; date=$day; start='10:00'; end='11:00'; reason='Camera repair'}
Invoke-RestMethod "$base/maintenance?date=$day" -Headers $ah
Invoke-RestMethod "$base/admin/maintenance/remove" -Method Post -Headers $ah -Body @{id=$block.data.id; reason='Repair complete'}
Invoke-RestMethod "$base/admin/room-status" -Method Post -Headers $ah -Body @{room=3; enabled='false'; reason='Floor closed'}
Invoke-RestMethod "$base/admin/room-status" -Method Post -Headers $ah -Body @{room=3; enabled='true'; reason='Floor reopened'}
Invoke-RestMethod "$base/admin/audit" -Headers $ah
~~~

## HTTP 接口

POST 使用 application/x-www-form-urlencoded。除注册、登录外均需 Authorization: Bearer 请求头，查询结果为 JSON。时间参数使用 yyyy-MM-dd 和 HH:mm，默认开放时间为 09:00–18:00，管理员可按星期或指定日期覆盖，按半小时预约，区间结束点不占用。

| 方法和路径 | 参数或用途 |
|---|---|
| POST /register、POST /login | username、password，登录返回 data.token |
| POST /logout | 空表单，撤销当前 token |
| GET /rooms | 所有房间、座位、设备及 enabled（布尔值） |
| GET /availability | date、start、end，可选 people 和 equipment，按容量升序 |
| GET /bookings、GET /my-bookings | date；公共日程对员工只显示匿名忙闲，管理员可看完整日程。/my-bookings 仅返回本人记录，可加 includeCancelled=true |
| POST /bookings | room、date、start、end、attendees，可选 equipment，返回 data.id |
| POST /reschedule | id、room、date、start、end、attendees，保留原设备要求 |
| POST /cancel | id |
| GET /maintenance | date，查看当天维护安排 |
| POST /admin/room-status | room、enabled（true/false）、reason |
| POST /admin/maintenance | room、date、start、end、reason，返回维护 id |
| POST /admin/maintenance/remove | id、reason |
| GET /admin/audit | 可选 from、to、page、size，按日期筛选并分页 |
| POST /bookings/recurring | 创建预约的参数加 rrule，例如 WEEKLY;COUNT=4；整批事务提交 |
| PUT /bookings/{id} | 改期，scope 默认 THIS，可选 THIS_AND_FUTURE |
| POST /bookings/{id}/cancel、POST /bookings/{id}/checkin | 取消或签到，使用空表单。签到也支持 POST /checkin 传 id |
| POST /admin/rooms | 创建或编辑房间，必填 name、capacity、reason；编辑传 id，可设 equipment、location、description、image、approval |
| POST /admin/rooms/delete | id、reason，有预约历史时返回 ROOM_IN_USE |
| POST /admin/calendar | kind、reason；weekly 传 room、weekday、start、end；override 传 room、date、start、end；holiday/workday 传 date |
| POST /admin/decision | id、approve（true/false）、reason，处理待审批预约 |
| POST /profile/email、GET /notifications | 设置本人邮箱（email），或查看最近 100 条站内通知 |
| GET /admin/dead-letters、POST /admin/dead-letters/replay | 查看失败邮件，按 id 重新投递 |
| GET /admin/reports/usage | from、to、granularity（week/month），最多 366 天 |

所有路径也支持 `/api` 前缀。创建或改期到需要审批的房间，须在会议开始前提交。免审批房间允许开始后 5 分钟内提交。预约须在 30 天内，每次最多 4 小时，每人每天最多 5 笔有效预约。日历规则 `weekly` 和 `override` 必须同时传入 `start` 和 `end`，全天关闭可显式传入两个 `00:00`。登录连续失败 5 次后锁定 15 分钟，同一 IP 每分钟最多发起 20 次登录请求。

报表按请求范围裁剪首尾周或月。可用分钟按当前房间状态和开放日历计算，并扣除维护时段。已订分钟只累计可用时段中已确认、已签到或已完成的预约。使用率等于已订分钟除以可用分钟；可用分钟为零时返回 `null`。

爽约率以要求签到且签到结果已确定的预约为分母，包括 `CHECKED_IN`、`COMPLETED` 和 `NO_SHOW`。分子为其中的 `NO_SHOW`。分母为零时，`noShowRate` 返回 `null`。预约总数 `bookings` 包含统计区间内的所有状态。

Docker 运行镜像自带 Python 3 和邮件脚本。配置 `ROOMBOOK_SMTP_HOST`、`ROOMBOOK_SMTP_USER`、`ROOMBOOK_SMTP_PASSWORD`、`ROOMBOOK_SMTP_FROM` 后，通过 SMTP over TLS 投递，默认端口 465。直接运行 JAR 时从含 `mail_delivery.py` 的项目根目录启动，可用 `ROOMBOOK_PYTHON` 指定 Python 3。未设置收件邮箱的账号只收站内信。

每个发送进程先在数据库中领取一条通知，提交领取事务后才联系邮箱。租约为 60 秒，发送子进程的等待上限为 15 秒。实例停止后，其他实例可在租约到期后的扫描中重新领取。完成更新必须匹配当次领取标识。失败后分别等待至少 30、60、120 秒，第 4 次失败转入死信。管理员重放会重置计数。默认扫描间隔为 30 秒。上线时先停旧版发送进程，再启用新版。若 SMTP 已接受邮件、进程却在写回前停止，接手实例可能再次发送，两次使用同一 Message-ID。

### 双实例投递验收与 HTTP 压测

项目根目录需要 Docker、Python 3.11+ 和 OpenSSL。以下命令构建正式运行镜像，测试脚本另起一次性 MySQL 8.4 数据库。邮件用本地 TLS 邮箱，脚本退出时移除它创建的容器。可将 `--case all` 改成 `mail` 或 `load` 单独复现。

```sh
docker build -t roombook-qa .
python test/system/run.py --image roombook-qa --case all --report system-run-local.json
```

邮件验收通过 HTTP 设置邮箱并预约。在发送进程已领取、SMTP 尚未收件时强制停止实例，观察另一实例接手。随后分别验证双实例领取、临时错误后的实际退避重试，以及连续失败后的人工重放。死信场景先检查每次退避期限，再把该测试通知的到期时间提前，以加快验收。

压测使用 k6 1.0.0 和两个 Spring Boot JVM，每个实例限制 2 CPU、600 MiB、4 个数据库连接，MySQL 限制 2 CPU、1 GiB，使用临时内存文件系统。压测期间停用业务后台任务。每个场景先预热 4 批，再以 4 组员工、24 天、每批 12 个并发 HTTP 请求顺序发出 96 批，每个实例各接一半。测量范围从首个请求开始至最后一个响应结束，包含 HTTP 和数据库处理。登录令牌和房间提前准备。脚本逐批断言成功数、冲突码，并在数据库核对预约、时段及预约成功通知。

结果记录请求吞吐、P95、HTTP 状态分布、MySQL 全局行锁等待计数及累计毫秒。Hikari 指标是各实例约每 20 毫秒采样的连接等待人数峰值。三组短时单机结果可用于分析竞争位置，生产容量需按实际硬件、数据规模及流量另测。[实测数据](docs/load-test.json) · [负载脚本](test/system/booking_load.js)

| 首轮实测，每组 1,152 个请求 | HTTP 201 / 409 / 5xx | 请求/秒 | HTTP P95 | InnoDB 行锁等待次数 | 两实例连接等待人数峰值 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 同房间、同时段 | 96 / 1,056 / 0 | 290.2 | 50.76 ms | 1,055 | 3 / 3 |
| 同房间、不同时段 | 1,152 / 0 / 0 | 466.1 | 27.51 ms | 1,056 | 2 / 2 |
| 不同房间、同时段 | 1,152 / 0 / 0 | 919.4 | 40.86 ms | 0 | 2 / 2 |

同房间的 12 个互不重叠时段全部预订成功，仍观察到锁等待，这与写入前先锁定房间记录的实现一致。分散到不同房间后吞吐提高，但该轮 P95 高于同房间错峰组。每组测量窗口仅约 1.3 至 4 秒。[本地邮箱故障验收结果](docs/mail-test.json)

在新环境复测，三组成功数和冲突数与首轮一致，未出现 5xx，逐笔核对了时段和成功通知。同房间错峰组仍有 1,056 次行锁等待，分散房间组仍为 0。两轮结果均来自单机短时负载。[第二轮邮件与压测原始报告](docs/system-run.json)

401 表示需要重新登录或凭证错误，403 表示权限不足，400 表示参数不合法。管理员替他人改期或取消必须提交 reason，操作与审计记录同事务提交。409 表示时段冲突、设备不满足、房间停用等业务冲突，具体原因在 code 和 message 字段中。

## 数据与并发规则

- 管理员可在会议开始前批准待审批预约。从开始时刻起，批准请求返回 HTTP 409 和 `APPROVAL_CLOSED`，待审批预约由扫描任务标记为 `EXPIRED`。管理员拒绝预约时，状态为 `REJECTED`。升级旧库时，有拒绝审计记录的过期预约会更正为 `REJECTED`。
- 按周开放时间、指定日期开放时间或节假日规则变更时，若新规则会影响尚未结束的有效预约，接口返回 HTTP 409 和 `data.conflicts` 预约清单。指定日期的开放时间优先于节假日和按周规则。
- 每次爽约都会给预约人发一条 `NO_SHOW` 站内通知。触发七天限制的那条通知会写明恢复预约的具体时间（上海时区）。在 `GET /notifications` 可查看本人通知。
- 缺少必填字段时，接口返回 HTTP 400 和 `INVALID_REQUEST`。例如管理员审批时漏填 `reason`，响应的 `message` 为 `Missing field: reason`。
- 升级前没有签到要求的预约免签到。会议结束后自动归档，仍计入预约总数，但不计入爽约率的分子或分母。新版创建的预约要求在开始后 15 分钟内签到，每累计三次爽约限制预约七天。
- 升级已使用签到功能的数据库时，系统按创建预约的审计记录识别当时需要签到的会议。对已被误记爽约的旧预约，迁移会记录纠正原因，并只用真实爽约记录重算受影响账号的处罚。
- 每次预约按半小时写入 slots，复合主键（房间、日期、起始分钟）阻止重复占用。改期时释放原时段和占用新时段在同一事务中完成，遇到冲突会回滚。
- 预约与维护通过房间版本号协调并发写入。
- 停用覆盖整个房间，若有尚未结束的预约则拒绝。维护仅针对指定日期的半开区间，已有预约或维护重叠时拒绝。结束时刻起可以重新预约。撤销维护或重新启用后，其他限制仍独立生效。

## AI 预约冲突推荐性能验证

先查询首选时段。遇到冲突且用户允许调整时间时，Java 用一条 SELECT 读取符合人数和设备要求的房间、当天开放规则，以及调整范围内的占用和维护记录。每间房用 48 位表示当天各半小时的可用性；一个候选的全部半小时连续可用，才参与排序。快照只用于本次推荐，确认预约时仍由数据库事务校验占用。

下表记录引入草稿持久化之前的推荐算法对比。在同一台 Windows 主机、Java 17 和 MySQL 8.0.26 下，对逐时段查询和批量查询运行相同基准。12 间符合条件的会议室分为三档容量，首选 14:00 开始、持续一小时，允许前后各调整四小时。每个场景单线程预热 30 次、计时 200 次，取排序后第 190 个耗时作为 P95。计时从 Java 接收结构化条件到生成预约草稿，模型推理和 HTTP 传输均在测量范围之外。

| 场景 | 优化前 SELECT | 优化后 SELECT | 优化前 P95 | 优化后 P95 |
| --- | ---: | ---: | ---: | ---: |
| 原时段有房 | 1 | 1 | 1.095 ms | 1.019 ms |
| 原时段冲突，14:30 有房 | 3 | 2 | 2.469 ms | 1.592 ms |
| 09:00–18:00 全部满房 | 17 | 2 | 9.597 ms | 1.932 ms |

当前版本计时包含把草稿写入 MySQL 的事务。使用 Docker、Java 17、MySQL 8.4 在同样三个场景各测 200 次，原时段有房、延后半小时有房、全天满房的 P95 分别为 2.050、2.019、2.182 ms，对应的 SELECT 次数为 1、2、2。两次测量环境不同。

基准逐次核对候选房间、时段和顺序，并对当前版本的查询次数设置断言。按前文“MySQL 集成测试”配置独立测试库和账号后，可以在项目根目录复测。控制台的 `REC_BENCH` 行输出本机 P95。

```powershell
$env:ROOMBOOK_RECOMMENDATION_BENCH = '1'
mvn -f platform/pom.xml "-Dtest=RecommendationBenchmarkTest" test
```

## 使用率报表性能验证

在同一台机器上，用 JDK 8 和 Derby 内存库生成 3 间会议室、732 条预约记录。按周生成报表，各预热 3 次，再取 7 次耗时的中位数。基线提交为 `044b20c`。两个日期范围分别对比，优化前后报表 JSON 的 SHA-256 均一致。

| 查询范围 | 优化前 SELECT 次数 | 优化后 SELECT 次数 | 优化前耗时 | 优化后耗时 |
| --- | ---: | ---: | ---: | ---: |
| 7 天 | 25 | 6 | 4.14 ms | 1.81 ms |
| 365 天 | 1,201 | 6 | 31.55 ms | 12.75 ms |

在 Windows 上运行 `.\run.ps1 -Test` 编译后，用以下命令复测当前版本。耗时随硬件和数据量变化。

```powershell
$jdk = Split-Path (Split-Path (Get-Command javac).Source)
$derby = if ($env:DERBY_JAR) { $env:DERBY_JAR } else { Join-Path $jdk 'db\lib\derby.jar' }
& (Join-Path $jdk 'bin\java.exe') -cp "out;$derby" rooms.UsageBenchmark
```

## 简历写法

**RoomBook 会议室预约系统**（Java 17、Spring Boot、MySQL 8、JDBC、Flyway、JUnit）

- 将登录会话和 AI 预约草稿持久化到 MySQL，让员工跨实例、跨浏览器恢复候选并继续确认。通过同一事务提交预约与回执，用双 JVM 验证服务重启与并发确认，用 Chrome 验证成功响应丢失后重试只生成一笔预约。
- 使用 InnoDB 房间行锁和半小时时段复合主键处理并发预约，通过 JDBC 事务保证改期失败可回滚。MySQL 集成测试验证 6 个并发请求争抢同一时段仅 1 笔成功，改期冲突时保留原预约与时段。
- 优化 AI 预约冲突推荐，批量读取房间日历并在 Java 中匹配连续空闲时段。在 12 间会议室全天满房的 MySQL 基准中，每次推荐的 SELECT 从 17 次降至 2 次，Java 推荐阶段 P95 从 9.60 ms 降至 1.93 ms。
- 将使用率报表改为按日期范围批量读取，以 BitSet 计算已订与可用时段的交集。在 732 条预约的 Derby 内存库基准中，365 天报表的 SELECT 次数从 1,201 降至 6，7 天和 365 天报表的 JSON 校验值均与优化前一致。
- 编写数据库升级逻辑，依据审计记录纠正历史爽约处罚，区分审批拒绝与自动过期。通过升级和重启测试核对预约状态、账户处罚及审计记录，并在 GitHub Actions 运行领域、HTTP 接口和报表回归测试。
