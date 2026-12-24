# 领域驱动设计（Domain-Driven Design，简称 DDD）

```text
[总领全局] DDD 的本质是应对“业务复杂性”的架构治理工具，而非单纯的代码规范
    │
    ├── 1. 战略设计 (Strategic)：统一语言 + 界限上下文 (划定团队/系统/数据边界)
                业务、开发、数仓团队 用同一套语言。
                明确核心域（如交易引擎）、支撑域（如优惠券）、通用域（如用户/通知），防止业务越界
                通过防腐层（ACL - Anti-Corruption Layer）来对接老系统或第三方系统，保证核心域模型的纯粹性，避免毒化。
                    新系统领域层 (OrderDomain) ----> Anti-Corruption Layer (防腐层) ----> 老旧 ERP 系统 (Legacy System)


    ├── 2. 后端架构落地 (Backend)：整洁架构/六边形架构 + 充血模型 (解决高耦合与高并发)
                -- MVC 贫血模型（Anemic Domain Model） Service 层：包含了所有的业务逻辑、校验规则、状态变更、数据库调用，沦为巨大的“面向过程”代码堆砌块
                    需要充血模型与业务下沉：将业务规则下沉到聚合根（Aggregate Root）和实体中
                    Domain Entity（领域实体）：既包含数据属性，又包含针对这些数据的业务行为与规则。
                   Service 层：只负责流程编排、事务控制、调用 Repository 持久化，不做具体的业务逻辑判断。
                -- 解耦数据存储与领域模型 Repository 实现类 来负责把 entity转化数据库的存储。
                -- 在核心高并发场景，采用 CQRS（命令查询职责分离）。写端（Command）严格遵循 DDD 聚合根保证数据强一致性；读端（Query）通过监听领域事件（Domain Events）异步同步到 ES 或 ClickHouse，实现高性能查询。”
    ├── 3. 数仓建模落地 (Data Warehousing)：主题域划分 + Data Mesh (解决数据口径冲突与血缘混乱)
                -- 确保数据源头与业务语义完全一致
                -- 数据即产品（Data as a Product）


    └── 4. 管理与工程避坑：过度设计规避、团队协同成本控制、新老系统渐进式重构
                -- 于简单的 CRUD 业务（如后台管理系统），坚决采用传统 MVC 贫血模型；只有在逻辑复杂度高的核心域（如计费、派单、库存）才强制落地 DDD。
```

## DDD特点：

- 1， 边界清晰（聚合与聚合根 Aggregate）：在外面套一把锁，规定必须通过谁（根节点）才能操作这一堆相关联的对象（一组对象的高内聚，不会暴露里面的单个对象） 【 面向对象与高内聚 (OOP)只是把操作属性封装在 class 里，只是针对一个 class】
- 2， 面向对象与高内聚：彻底践行 OOP，把“数据”和“改变数据的方法”封装在一起（业务逻辑）。
- 3， 架构解耦：通过依赖倒置原则（DIP），业务领域层（Domain Layer）处于核心，完全不依赖外层的 DB、HTTP、Redis，真正实现业务逻辑与技术基础设施解耦。

## 在 DDD 中识别 实体（Entity）与值对象（Value Object） 有什么用：

- 1，实体（Entity）是有状态且可变的：由于实体的值随时间改变，在多线程/分布式高并发修改时，必须引入锁（如乐观锁 version 或悲观锁 FOR UPDATE）来保证一致性
- 2， 值对象（Value Object）是绝对不可变（Immutable）的，不用锁，直接换，不用修改。
- 3， 简化持久化设计与数据库映射，比如 order 这个实体有 ID， 它对应的 address 是值对象，不用单独建表，
    - 关系型数据库（MySQL）：可以直接将 Address 的字段（province, city, street）直接嵌入（Embed）到 t_order 订单主表中（使用 JPA 的 @Embedded 或 MyBatis 的 JSON 格式存储）
    - 文档型数据库（MongoDB）：直接作为内嵌 JSON 文档存入 order 文档中
    - 不需要 join

Embed 默认在 mysql 上会在 order 表里平铺address 里的字段，可以用 converter 转化为 json 存储。

- 用 JSON 类型存储可以添加索引，增强查询效率。
- 也可以用CQRS的方式，单独存储索引到 ES来帮助查询。
- 还可以垂直分表，order 存基本信息， order_text 存储冷数据。

## 数仓分层通常是：

ODS → DWD → DWS → ADS    ODS 保真，DWD 保明细，DWS 做汇总，ADS 做应用。

### ODS：Operational Data Store，贴源层

- 从业务库、日志、消息队列同步原始数据
- 尽量保真，轻度清洗
- 保留历史，方便追溯
- 常用 CDC、DataX、Flink 等接入
- 比如：订单表、用户表、支付表、商品表原样同步。

### DWD：Data Warehouse Detail，明细层

- 对 ODS 做清洗、去重、标准化、脱敏、异常过滤
- 维度退化、拉链处理、空值处理
- 保持业务过程明细，粒度最细
- 一行通常代表一个业务事件或一条业务明细
- 比如：订单明细事实表，清洗无效订单，关联用户、商品维度。

### DWS：Data Warehouse Summary，汇总层

- 按主题、维度、时间粒度做聚合
- 形成宽表，减少下游重复计算
- 常见：用户日汇总、商品日汇总、品类日汇总、渠道日汇总
- 比如：用户每日下单金额、商品每日销量、品类每日 GMV。

### ADS：Application Data Store，应用层

- 面向具体应用：报表、看板、接口、标签、推荐、风控
- 高度聚合，指标直接可用
- 按应用需求组织，不强求全局
- 比如：CEO 看板、运营日报、用户画像标签、推荐特征表。

## CDC = Change Data Capture，变更数据捕获

**核心思想：**不直接全量抽源库，而是捕获源库中数据的“新增、修改、删除”变更，然后实时/准实时同步到下游，比如同步到 ODS、数仓、Kafka、ES、缓存等

### 具体实现

- 1， 基于查询轮询： 比如按 updated_at、id、版本号轮询 `select * from order where updated_at > last_time;`
- 2， 基于触发器 在源表上建 trigger，数据变更时写入一张变更日志表，下游再抽变更表。 基本不用。
- 3， 基于数据库日志 MySQL：解析 `binlog` （工具 `canal`）， PostgreSQL：解析 `WAL`
- 4， 快照 + 增量日志： 先做一次全量快照，再接着从日志位点做增量  Flink CDC 的全增量一体化
- 5， 应用双写 / 事件驱动： 写的同时发 Kafka

**一致性一句话：**幂等、可重放、可对账、断点续传、最终一致。

**数据血缘（Data Lineage，数据血统/数据链路）** 指的是数据在整个生命周期中，从产生、流转、加工、转换到最终被消费的全过程追踪记录

## Mysql 聚族索引， 幻读

在 InnoDB 存储引擎中，“表即索引，索引即数据”（Table is Index）。

**聚簇索引（Clustered Index）：**它的 B+ 树叶子节点（Leaf Node）直接存放了整行整行的完整数据。所以，聚簇索引本身就是表的数据主体

**非聚簇索引（Secondary Index / 二级索引）：**它的叶子节点不存完整数据，只存放 “二级索引列的值 + 对应的主键值”。通过它查数据时，先找到主键值，再拿着主键值去聚簇索引里“回表”查到完整数据。

### 叶子节点中每一行记录的物理内存/磁盘布局：

（systeminfo 下的表里记录着表的 meta 信息，包含主键是什么字段）

```text
┌─────────────────┬─────────────────┬─────────────────┬──────────────────┬─────────────────┬──────────────────┐
│  Record Header  │   DB_TRX_ID     │   DB_ROLL_PTR   │     order_id     │     user_id     │      amount      │
│  (记录头/5字节)  │   (事务ID/6字节) │  (回滚指针/7字节)│    (主键列/用户) │    (普通列/用户) │    (普通列/用户) │
└─────────────────┴─────────────────┴─────────────────┴──────────────────┴─────────────────┴──────────────────┘
```

**记录头：**包含变长列长度列表、NULL 值列表、下一条记录的物理偏移相对指针等

### 减少回表主要方法：

1. 使用覆盖索引（Covering Index）, 建立联合索引（Composite Index），把 SELECT 列表中需要的字段全部包含到索引中。这个索引叶子节点本身就包含索引的所有字段和 PK。
2. 延迟关联（Deferred Join）。 查数据时，使用二级索引把符合条件的 PK 查出来，然后才用 id 去主表 join PK 直接定位数据。
3. 读写分离与 CQRS

**幻读**---就是同一个事务中，多次同一个查询读取的内容不一样， 会读到 别的事务新提交的 insert 内容 或者读不到了被删掉的内容。

同一个事务里多次查询看到同一条记录有被更新的内容，也就是 update ，属于 不可重复读的范畴。

**Mysql  RC (Read Committed)**

- 解决脏读（没有提交就能读）
- 没有解决不可重复读
- 没有解决幻读
- 但是并发度高，行锁为主。不会使用间隙锁（Gap Lock）

**RC 级别：**事务中的每一个 SELECT 语句开始时，都会重新生成一个全新的 ReadView（一致性视图），而 RR只有第一次生成。

`UPDATE xx SET aa="" WHERE value >= yy`，  RC 级别下，它依然只有行锁（Record Lock），没有间隙锁。 它会扫描所有满足 value >= yy 的现有记录，并对这些记录逐一加上排他行锁（X 锁）

如果 value 这个字段没有索引，在 RR 级别中用间隙锁消耗比较大，比 value 大的数没有规律的分布在聚合索引节点上，基本上就是把表锁住了。如果有二级索引，叶子节点的值都是按 value 增序排列，
把查到的第一个节点后面都锁住就可以了。如果一个 value 值 对应了 多条主键， 这个叶子节点就会是多个，而不是一个，按主键递增排列。

order by 如果命中二级索引，性能会好很多，不用默认建零时表，存数据排序了，同样group by 做聚合，（group by本质是先排序（Sorting），后分组（Grouping）），如果命中索引
直接从叶子节点往后顺序读，如果值变化了就证明新的一组值要来了， 没有变化就直接聚合，比如累加，效率很高

B+ 树是一个多叉树，一个节点可以有多个子节点，而不是二叉树那样最多只有两个子节点。

1. B+ 树的节点不等于一条数据。一个叶子节点实际上对应一个数据页（Page），一个 Page 可以存放很多条记录。
2. B+ 树的节点之间有逻辑指针，但它们不要求在磁盘文件中物理连续。连接的Page Number 也不一定连续， 比如 page50 ---> page100 ---> page51 ，
    每页固定 16KB，知道页号就能定位到物理 offset。记录按主键排序，读的时候可以顺着这个页号（相当于双向链表）指向不停的读。
3. InnoDB 基本页大小都是 16KB（默认配置）， 设非叶子节点有 15KB 保存子节点连接(保存索引键值和子页号) ：15KB*1024/20（每条子节点消耗） = 768 个子节点，
     如果一个叶子节点 70 条记录，768*70=5 万条数据。中间再加一层 768*768*70 大概 4 千万条数据。
4. InnoDB 的 Page 内部，记录（行数据）按照主键顺序通过逻辑指针连接，但记录的物理存储位置不要求连续，也就是说行 A 后面可能有空闲空间，哪个字段长度变化了有地方存。
    但是还是有页分裂的情况发生。子页分裂，也可能导致父页分裂。
5. .ibd 文件包含了叶子节点对应 page ，也包含非叶子节点的 page，包含聚族索引，也包含二级索引。读取 page 的时候会放人Buffer Pool（缓冲池）， 更改了 buffer pool 的页叫 dirty page，同时会写入Redo Log（WAL），后期 flush 刷盘。

**Mysql  RR (Repeatable Read)**

- 解决脏读（没有提交就能读）
- 解决不可重复读
- 基本解决幻读
- 并发度略低，间隙锁较多。

## Check-then-Action

**大模型 Token 收费的例子：** 三种套餐，按月份订的基本套餐有固定额度 token， 还有一个月内有效的补充套餐有固定额度token，可以买多次，到期清零； 最后还有个没有过期时间的 token 套餐，可以一直用。

用户消费的时候，消费事件过来，从剩余 token 里去扣，从有效期看，哪个先到期，扣哪一个。这样用户可以看到哪个套餐还剩余多少。

因为这个grant 也就是购买套餐记录是多条，扣减的时候一个记录的剩余量不够了就扣下一个套餐。也就是每条 grant 记录要对应有剩余量是多少。

假设 base 一条， 月中的时候买了一条补充套餐， 又买了一条没有到期时间的套餐，共三条。

- 1，锁方案：

    - 不要去 `select for update` 每一条，并发的时候容易死锁， 比如各锁住的三条中的两条。
    - mysql 有 " `SELECT GET_LOCK('lock_name', timeout)` " 内置的函数，如`SELECT GET_LOCK('user_token_12345', 3);`3 秒超时
    - `SELECT RELEASE_LOCK('user_token_lock_12345')` 会释放锁。 用这个来拿锁。同一个用户并发量并不是那么大，快速更新。

- 2， 无锁方案：

    循环这三条记录，记录按失效日期升序，每条记录 先查询剩余量  ，把它和 要扣的值取最小值，也就是改记录要扣的值， while true 循环 去扣，where 条件是剩余值要大于这个算出来要扣的值，如果数据库返回影响行数为 1，证明扣成功，为 0 的话 while true 重试， 如果重试中余额《=0 了就 break 这个 while，进入下一个记录的扣除尝试。

    同时进入每条前判断 还要扣掉的值是否到 0 了， 到 0 就退出了， 三条过完，要扣的值还没有到 0，证明欠费了。

    每次扣减的 trsanction 记录下来，最终不足的部分也记录下来。

    外层加上事务保护失败情况下数据的一致性。

- 3， 笨重的就像 sku 扣库存，引入 redis 的 lua 脚本。数据从 db load 到 redis。

## 锁：

1. 行锁（Record Lock）：锁住具体的某一行索引记录。防止其他事务修改或删除该行。
2. 间隙锁（Gap Lock）：锁住两个索引记录之间的开区间（不包含边界记录本身）。防止其他事务在该间隙中插入（INSERT）新数据。
3. 临键锁（Next-Key Lock）：InnoDB 在 RR（Repeatable Read） 隔离级别下默认的加锁单位。 行锁 + 间隙锁的结合（
    左开右闭区间， 就是间隙锁加上区间点位本身， 比如 select id> 5, 数据 有 id 8 和 10. 实际区间 (5,8] (8 10] (10,+无穷)。  ）。

**快照读 Snapshot Read：** 普通的 `SELECT * FROM t WHERE ...`

**当前读 Current Read：** `SELECT ... FOR UPDATE、SELECT ... LOCK IN SHARE MODE、UPDATE、DELETE`。读取最新提交的数据，并对相关记录加锁。

## mysql怎么解决幻读：

- 1， 快照读 靠 MVCC（Multi-Version Concurrency Control，多版本并发控制）。 MVCC 让读不加锁，写不阻塞读。

    第一次快照读的时候会创建 ReadView（读视图），它核心只包含 4 个关键变量：

    - **m_ids：**在生成 ReadView 的这一刻，全局所有活跃（已开启但还没提交）的事务 ID 列表（比如：[100, 102]）。
    - **min_trx_id：**m_ids 里的最小值（即最早开启且还没提交的事务 ID，比如 100）， 如 m_ids为空，就等于max_trx_id
    - **max_trx_id：**生成 ReadView 时，系统准备分配给下一个新事务的 ID（可以理解为当前最大事务 ID + 1，比如 105）。
    - **creator_trx_id：**创建这个 ReadView 的当前事务本身的 ID（如果只是纯查询，通常为 0）。

    每条数据有隐式的字段 DB_TRX_ID（事务 ID）和 DB_ROLL_PTR（回滚指针）。每次数据被修改，旧版本都会被存入 Undo Log，通过回滚指针串成一条“历史快照链”。这是 MVCC 的数据来源。

    查到数据后，比较当前的DB_TRX_ID 是否大于等于min_trx_id， 成立说明后面提交的，不可见， 然后从回滚指针去找历史记录，直到找到结果。

- 2，当前读 Current Read： `SELECT ... FOR UPDATE` ， 要读取最新提交的数据，但是不能出现幻读，那只能锁了，让新改动和插入阻塞。

    语句`SELECT * FROM user WHERE id > 5 FOR UPDATE` 。 (5,8] (8 10] (10,+无穷)相临键锁 导致 >5的数据被锁住。 更新插入不了。

    语句`UPDATE user SET status = 'DISABLED' WHERE id > 5`。  也会导致 >5 id 数据区间被锁。

- 3，特殊情况还是能看到别人的提交

    - 3.1 更改别人的提交， 记录事务 id 变成自己的事务 id，就会突破不可见的限制。
        比如快照读的时候，别的事务提交新的插入，MVCC 的 readview 导致不可见，但是接着直接去 update 这条数据，就变得可见了。
    - 3.2 同理，第一次是快照读， 后面别的事务提交不可见， 第二次采用当前读，数据就可见了。

Mysql 的标准或者默认隔离级别是 Repeatable Read，只是它比标准做了增强，能解决大部分幻读：

- **脏读：** 能读到未提交的更改。
- **不可重复读：** 针对的是已经读取过的“某一行记录“。你读取了它，别人改了它（UPDATE）并提交，你再次读取时内容变了
- **幻读：**它指由于其他事务的介入，导致你用同一个条件（WHERE 子句）去检索时，查出来的“记录集合（多少行）”发生了变化

> 举个 UPDATE 导致幻读的例子：你在事务 A 中执行 `SELECT * FROM user WHERE status = 1`，查到了 5 个人。
>
> 此时事务 B 把另一个 status = 0 的用户修改（UPDATE）成了 status = 1 并提交。
>
> 当你事务 A 再次执行 `SELECT * FROM user WHERE status = 1` 时，发现变成了 6 个人——虽然没有人做 INSERT，但凭空多出了一条记录（幽灵/幻觉），这在现代理论中也是标准的幻读

## SQL 函数 lead/lag

### 语法：

```sql
LEAD(expression, [offset], [default]) OVER (
    [PARTITION BY partition_expression]
    ORDER BY sort_expression [ASC | DESC]
)
```

```sql
WITH monitored_transactions AS (
    -- 1. Filter completed transactions for monitored IBANs
    SELECT
        t.sender,
        CAST(t.dt AS TIMESTAMP) AS txn_time
    FROM transactions t
    INNER JOIN monitor m ON t.sender = m.iban
    WHERE LOWER(t.completed) = 'yes'
),
flagged_breaks AS (
    -- 2. Detect gaps greater than 24 hours (86,400 seconds)
    SELECT
        sender,
        txn_time,
        CASE
            WHEN LAG(txn_time) OVER (PARTITION BY sender ORDER BY txn_time) IS NULL THEN 1
            WHEN txn_time - LAG(txn_time) OVER (PARTITION BY sender ORDER BY txn_time) > INTERVAL '24 hours' THEN 1
            ELSE 0
        END AS is_new_sequence
    FROM monitored_transactions
),
grouped_sequences AS (
    -- 3. Assign unique sequence IDs via running cumulative sum
    SELECT
        sender,
        txn_time,
        SUM(is_new_sequence) OVER (PARTITION BY sender ORDER BY txn_time) AS seq_id
    FROM flagged_breaks
),
sequence_metrics AS (
    -- 4. Calculate length per sequence; filter for length >= 2
    SELECT
        sender,
        seq_id,
        COUNT(*) AS seq_length
    FROM grouped_sequences
    GROUP BY sender, seq_id
    HAVING COUNT(*) >= 2
)
-- 5. Format final output aggregations
SELECT
    sender,
    STRING_AGG(seq_length::TEXT, ',' ORDER BY seq_length DESC) AS sequences_lengths,
     -- mysql 用 GROUP_CONCAT(seq_length ORDER BY seq_length DESC SEPARATOR ',') AS sequences_lengths
    SUM(seq_length) AS sequences_total
FROM sequence_metrics
GROUP BY sender
ORDER BY sequences_total DESC;
```

## CONCAT

```sql
-- PostgreSQL / MySQL 均支持
SELECT CONCAT('Hello', ' ', 'World');
-- 结果: 'Hello World'

-- 处理 NULL 时（PostgreSQL 优势）
SELECT CONCAT('User: ', NULL, 'Admin');
-- PostgreSQL 结果: 'User: Admin' (忽略 NULL)
-- MySQL 结果: NULL
```

## CONCAT With Separator

```sql
-- PostgreSQL / MySQL 均支持
SELECT CONCAT_WS('-', '2026', '10', '23');
-- 结果: '2026-10-23'

SELECT CONCAT_WS(',', 'A', NULL, 'B');
-- 结果: 'A,B' (自动跳过 NULL，不会多出一个逗号)
```

## ROW_NUMBER

**RANK()（稀疏/有跳跃）：**如果是第 1 名、第 1 名（并列），接下来就是 第 3 名（跳过了 2）。

**DENSE_RANK()（紧密/无跳跃）：**如果是第 1 名、第 1 名（并列），接下来依然是 第 2 名。序号永远是紧密连续的（1, 1, 2, 3...），这就是为什么叫 Dense（紧密的）。

**ROW_NUMBER()** orderby 的值相等也会分不同的名次。

## Hibernate

Hibernate 通过 Session（对应 JPA 的EntityManager） 来操作 Entity， 他们对应的 “管理器”（SessionFactory vs EntityManagerFactory）

Session 对应 Entity操作一般是先查询，然后在更改，Sesion 后续会刷回 DB。

如果是原子性更改，就有并发性风险，常用解决方案：

- 1， Redis 分布式锁。 缺点是，引入了Redis 依赖和维护， 所有的并发必须要从 Redis 拿锁

- 2， Hibernate 在 Entity 里用 @Version 修饰一个 DB 里专门做版本的字段，更改的时候会在 where 里 versionField= oldVersion. 乐观锁方案。

    **缺点是：** 其他地方改数据的应用也需要遵守更新数据的同时也需要更新 version 字段。 并且额外要维护一个版本字段。

- 3， 悲观锁方案， 让 SQL 生成 带 for update的语句： `SELECT ... FOR UPDATE`， 从而读的时候拿到临键锁。

    ```java
    Account account = entityManager.find(
        Account.class,
        accountId,
        LockModeType.PESSIMISTIC_WRITE
    );
    ```

    **缺点是：** 要小心事务不能非常耗时 加 高并发，这样锁被占久了影响性能，导致阻塞或者DB 链接超载。

- 4， 充分利用数据的锁能力，用 JPQL

    ```java
    @Modifying
    @Query("UPDATE Account a SET a.balance = a.balance + :amount WHERE a.id = :id")
    int updateBalance(@Param("id") Long id, @Param("amount") BigDecimal amount);
    ```

    **缺点是：** 功能比较简单单一。 把核心任务做成这种放在事务里，比较推荐。 如 DB 压力大，可以考虑 Redis 方案。

有Spring `@Transactional` 后， 就不用管 `session` 的开闭和提交了， Spring 代理托管了。

否则得写这种原生代码：

```java
// 1. 初始化 SessionFactory（通常是单例全局共享）
        SessionFactory factory = new Configuration().configure().buildSessionFactory();

// 2. 使用 try-with-resources 自动关闭 Session
        try (Session session = factory.openSession()) {
            // 3. 开启事务
            session.beginTransaction();

            try {
                // 执行业务操作（例如查询或保存）
                User user = session.get(User.class, 1L);
                System.out.println(user.getName());

                // 4. 提交事务
                session.getTransaction().commit();
            } catch (Exception e) {
                // 异常时回滚事务
                session.getTransaction().rollback();
                throw e;
            }
        } // 离开作用域时，session.close() 会被自动调用，一级缓存销毁
```

Hibernate 一级缓存是与单个 Session 绑定且默认开启的事务级缓存，而二级缓存则是跨 Session 共享、需要显式配置的应用级全局缓存，比如用 redis， 基本不用。

### JPQL （Java Persistence Query Language) 注意点：

- 1， 查询本身不走一级缓存

    - `session.get()` 或 `entityManager.find()`（通过主键查询）时，Hibernate 会先去一级缓存（Map）里找，找不到才查数据库
    - 如 `SELECT u FROM User u WHERE u.age > 18` 无论如何都会向数据库发送一条真实的 SQL，不会去一级缓存里“检索”满足条件的对象集合

- 2， JPQL 会影响缓存：

    - 2.1 执行 JPQL 本身的 session 会在执行前 flush，确保最新的改动刷到 DB， JPQL 能查询到。
    - 2.2  查询后，如果一级缓存没有，会自动放进去， 如果有重复的一模一样的，会丢弃查回来的，复用原来在缓存的（这里虽然查了缓存，是先查了 db 后做比较）。

