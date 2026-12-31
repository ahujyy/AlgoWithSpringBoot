- Elasticsearch： 把数据拆成多个 Shard，利用倒排索引完成分布式搜索。
- HBase： 把表拆成多个 Region，由 RegionServer 负责管理和读写这些 Region。
- Cassandra： 把数据按照 Partition Key 计算 Token，通过一致性哈希决定哪些节点负责存储。
- MongoDB： 把 Collection 按 Shard Key 分成 Chunk，再分布到不同 Shard 上。

**思路：** 怎么读， 怎么写， 节点挂了怎么恢复。问题背后 会想到 架构里节点有什么角色，数据存在哪里，怎么分片，数据怎么实现一致性。

## 底层存储引擎对比

这部分能够把四种数据库的内部实现联系起来。

| 对比 | Elasticsearch | HBase | Cassandra | MongoDB |
| --- | --- | --- | --- | --- |
| 底层核心 | Lucene | HFile + HDFS | LSM Tree | WiredTiger |
| 内存结构 | Indexing Buffer 等 | MemStore | Memtable | WiredTiger Cache |
| 日志机制 | Translog | WAL | Commit Log | Journal |
| 磁盘数据 | Lucene Segment | HFile | SSTable | WiredTiger 数据文件 |
| 文件合并 | Segment Merge | Compaction | Compaction | 存储引擎内部管理 |
| 查询优化 | 倒排索引、BKD Tree 等 | RowKey、BlockCache、Bloom Filter | Bloom Filter、Partition Index | B-Tree 索引等 |

MongoDB 并不是 HBase、Cassandra 那种典型的 LSM Tree 数据组织模型。它的索引和存储引擎更接近传统数据库的 B-Tree 体系。

ES 的 Primary/Replica 不是简单的异步消息复制。写入过程中由 Primary 协调副本操作，并根据 Active Shard、写入确认等条件处理结果。

**一致性比较：**

| 数据库 | 主要一致性设计 | 写入确认 | 主要特点 |
| --- | --- | --- | --- |
| ES | Primary + Replica 同步复制流程 | 根据 Active Shard 等配置 | 搜索可见性受 Refresh 影响 |
| HBase | WAL + HDFS 持久化 + Region 管理 | 写入路径成功后返回 | 单行操作具有强一致性语义 |
| Cassandra | Tunable Consistency | ONE、QUORUM、ALL 等 | 可以按请求调节一致性与可用性 |
| MongoDB | Replica Set + Read/Write Concern | w:1、majority 等 | 默认主节点写入，复制通常异步 |

- **Elasticsearch：**搜索和分析场景 /
- **HBase：**海量数据随机读写 /
- **Cassandra：**高可用、全球分布式写入。 AP 倾向性明显 /
- **MongoDB：**灵活的业务文档存储

### 1. 数据如何分布？

- ES：Routing Hash 决定 Shard。
- HBase：RowKey Range 决定 Region。
- Cassandra：Partition Key Hash 决定 Token。
- MongoDB：Shard Key 决定 Chunk。

### 2. 请求如何路由？

- ES：Coordinating Node。
- HBase：Client + hbase:meta。
- Cassandra：Coordinator。
- MongoDB：mongos。

### 3. 数据如何复制？

- ES：Primary / Replica Shard。
- HBase：HDFS 副本及 Region 故障恢复机制。
- Cassandra：多 Replica + Consistency Level。
- MongoDB：Replica Set + Oplog。

### 4. 节点宕机如何恢复？

- ES：Replica Promotion。
- HBase：Region Reassignment + WAL Replay。
- Cassandra：其他 Replica 继续服务 + Repair。
- MongoDB：Replica Set Election。

## MongoDB

MongoDB 是一个文档型的 NoSQL 数据库，数据以 BSON 格式存储，天然贴近应用层的对象结构。

> （  • **JSONB 和 BSON 的核心差异：**
>
> • 数据类型范围：JSONB 严格贴合标准 JSON 类型（数字统一为 numeric，没有原生日期或二进制类型）；BSON 则自带 Date、ObjectId、BinData 等丰富类型。
>
> • 内部结构与索引：JSONB 会去重重复的键、打乱键的顺序，并支持强大的 GIN 倒排索引，可以高效检索文档内部任意嵌套键值；BSON 保留字段顺序，带有长度前缀，方便 MongoDB 引擎直接跳过字段或做原地局部更新。
>
> • 网络传输：PostgreSQL 即使存成 JSONB，通过网络传给客户端时通常还是序列化成 JSON 文本；而 MongoDB 的驱动和数据库之间直接传 BSON 二进制
>
> ）

它的核心设计取舍是用 Schema的灵活性 换 查询的自由度，用 分片和副本集 获得 横向扩展和高可用，所以它最适合 数据结构多变、读写量大、查询模式以单文档或聚合为主的场景。建模时通常要按查询模式做反范式，把需要一起读的数据嵌在同一个文档里。

MongoDB 的架构重点是两个维度：

1. Replica Set：解决数据复制和高可用。
2. Sharded Cluster：解决数据水平拆分和扩展。

### MongoDB从 副本集 演进到 分片集群：

副本集Replica Set 可以理解成 mysql 主从模式，从实例通过binlog同步数据， 而 RS 里有 primary 和 多个 secondary节点，secondary 发现primary心跳没了可以选举新的 primary。

primary 负责写请求，secondary同步数据通过Oplog（操作日志）。Arbiter 只参加选举。

Sharded Cluster 分片集群模式 解决单个 Replica Set 的存储容量和处理能力上限。这时候一台机器上可以有多个 shard。 这时候 primary shard 分片加上从分片就是一个副本集Replica Set。

Shard 存数据的地方有了， 还少两样：

- **A：** 路由mongos（处理请求路由和结果聚合，相当于 ES 的任意一个节点可充当的 codinator 角色，不过这个一般是独立节点）
- **B:**  Config Server：配置服务器 通常以 Config Server Replica Set（CSRS）的形式部署, 高可用。 它保存了哪些 database，collection 被分片（也可以支持不分片，就会放在一个默认的 shard 里），
  同时保存了Shard Key 是什么， Chunk的范围（哪些 key 的值），chunk 属于哪个 Shard。 这里的 chunk 的引入就像 Cassandra 里全局的 token ring 环(VNode（Virtual Node)细化范围 )， 细分范围，减少热点。

**Shard Key 的两种主要分布方式：**

1. Range Sharding。 有点像 Hbase 里 hbase:meta 里 表的 rowkey 范围对应的 region。 而这里 key 的范围对应 chunk
2. Hashed Sharding. 对 Shard Key 进行哈希, 写入分布更加均匀,降低热点。

**Chunk 的两个概念：**

- **Chunk Split**---随着数据增长， 将一个 Chunk 拆成多个 Chunk，其实是 Chunk 负责的范围划分， 一个 shard 对应多个 chunk，物理上没有 Churk 直接对应的东西。
- **Chunk Migration**----MongoDB 的 Balancer 会根据数据分布情况，在 Shard 之间迁移 Chunk。

### 查询：

- **Targeted Query** ---- 按照 shard key 查询，清楚知道哪个 shard。
- **Scatter-Gather Query**---- 没有包含 shard key， mongos 无法判断哪个 shard， 要全集群查询，然后聚合。
- **Read Preference：** primary（默认），primaryPreferred，secondary，secondaryPreferred，nearest。

### 写：

MongoDB 的 Replica Set 默认写 Primary，Secondary 异步复制。

`writeConcern: { w: "majority" }`， 可以要求多数数据承载成员确认写入。

如果一个 collection 被分片了， 它就按照 chunk 的范围把数据分散写入到集群对应的主分片里，secondary shard 同步数据。

ES 是每个 index 都有自己的 shard 分片，然后被 master 安排在多个 data node 上。  Hbase 的表的 region 也是自己拥有定义，被配到不同的 regionserver 上。而 MongoDB 的分片是集群层面的。

## ElasticSearch

Elasticsearch（简称 ES）底层基于 Lucene。一个 Lucene Index 是一个完整的搜索索引，可以理解为一个本地搜索引擎
Elasticsearch 在 Lucene 之上增加了分布式能力： 集群管理，数据分片，数据副本，节点管理，分布式搜索，查询结果合并。
比如创建一个 Index，可以有多个 Primary Shard， 每个 shard 有 对应的多副本Replica 。

### 节点角色：

- 它有**Master Node**，这点和 Hbase 有点像。功能是 集群管理、元数据、节点管理。 Master 不负责普通的搜索和文档读写。
- **Data Node：**真正存储数据的节点。
- **Ingest Node：**数据预处理节点 （字段转换，日期格式处理）。Ingest 角色可以和其他角色组合，也可以独立部署
- **Coordinating Node：**请求协调者， ES 是搜索，所以要聚合各个 shard 的结果，按分数排序

ES 的 Replica 不是传统意义上只能用于灾备的备份，而是可以直接参与搜索请求的正常副本，分担读的压力。

ES 写入的时候，根据文档的 routing 值计算 Shard，一般是_id 来说算， 找到该 index 的某个分片 shard， Primary 执行写入，并将操作转发到对应 Replica，等待副本确认。

ES 使用 Refresh 机制使新写入的文档对搜索可见（生成segment），默认 Refresh 周期通常为 1 秒。 这个和flush 是分开的， flush 是Lucene commit， 比较昂贵， 就是把内存中的 segment  刷入盘，这样对应的内存数据的 translog 老数据可以 不用了，可以清除

ES 查询过程分为两个阶段：

- **Query Phase**。 让每个 Shard 在本地执行搜索，返回候选文档及必要的排序信息，由协调节点完成全局排序。 比如要top3， 每个 shard 都要返回top3， cordinating node 排序整理。
- **Fetch Phase**。 拿文档完整的 _source 内容

**非常重要的性能问题：**深分页，比如要 { "from": 100000, "size": 20 }, 每个 shard 要 100020 条。

**解决方案：** PIT 全称 Point In Time + search_after ， 创建一个固定的索引视图，让多次分页查询基于同一份数据快照，有两个条件：

- 第一，必须有稳定的排序条件。比如只按照 create_time 排序，可能存在很多记录时间相同。
- 第二，search_after 不适合随机跳页。也就是说下一页依赖上一页中排序最后一条的create_time。

search_after 作为一个参数传入查询条件中，它的值是上一页最后一条记录的排序值 。 核心思想 不再告诉 ES 跳过前面多少条，而是告诉它从上一页最后一条记录之后继续查询。也就是下一页的内容除了前面 search 的条件外，
已经知道了每个 shard 下一页内容必须符合某个字段值大于上一页最后一条记录的排序值， 比如上面的情况每个 shard就只用返回 20 条就可以了。

## HBase

HBase 是一个分布式、面向列族的 NoSQL 数据库，通常运行在 Hadoop/HDFS 体系之上，主要解决海量数据的随机读写问题

### 组件：

- **HMaster** 集群管理、Region 分配、负载均衡，  HBase 可以有多个 Master 实例，通常是 Active/Standby 模式。
- **RegionServer** 承载 Region，处理数据读写
- **Region** 表的数据分片
- **ZooKeeper** 协助集群协调、Master 选举和节点状态管理
- **HDFS** 底层数据持久化存储
- **hbase:meta** 记录 Region 的元数据信息，它是 HBase 系统表/元数据表（只有一个 Region）， zookeeper 记录它当前所在的 RegionServer 地址（对应的 znode 路径通常是 /hbase/meta-region-server）客户端找 rs 读这个表。

### 表相关概念：

- **table** | 表 | 一张逻辑数据表
- **RowKey** | 行键 | 每条记录的唯一标识
- **Column Family** | 列族 | 一组相关列的集合
- **Column Qualifier** | 列限定符 | 列族内部具体的列
- **Cell** | 单元格 | 某行某列的一个值

```text
Table
  |
  +-- Region 1
        |
        +-- Store1 (Column Family 1)
        |     |
        |     +-- MemStore
        |     +-- StoreFile / HFile
        |
        +-- Store2 (Column Family 2)
              |
              +-- MemStore
              +-- StoreFile / HFile
```

写入时，先写 WAL ， 然后写 memStore。 WAL 也是存在 HDFS 上的， 如果 region server 挂了，master 安排别的 region server 加载挂掉的 regions，读对应的 WAL ，先要 split 成多个 region（WAL Splitting），因为 WAL 是region server 里的所有 region 共享的。

HBase 的 Table 会根据 RowKey 的范围被切分为多个 Region（可以自定义）， HBase 的路由主要有客户端完成的， 它不用每次都读 Hbase：meta， 它有缓存，直接从rowkey 定位到 region， 再从 region定位到哪个 region server。

Region 也可以拆分和迁移。

MemStore 是写入数据时使用的内存结构， 达到 Flush 条件时，会将数据写入 HFile， HFile是不可变有序文件。

当 HFile 越来越多时，读取一个 RowKey 可能需要检查多个文件，HBase 会执行 Compaction（Minor Compaction/Major Compaction）

BlockCache 是 HBase 用来缓存 HFile 数据块的缓存机制，主要服务于读取。读的时候BlockCache没有命中， 必要时结合 MemStore 中尚未 Flush 的数据。

## Cassandra

典型的 Peer-to-Peer（对等节点）架构，所有节点地位基本平等，它没有 master 节点，它通过 Gossip、Partitioner、Replica、Coordinator、Paxos 等机制处理集群成员管理、请求协调和部分一致性操作

每个节点都可以存储数据， 按 keyspace ---> table ----> xx.db/xx 其他数据文件。  这种物理结构决定了某个 table 在此节点的保存是分不开对应的 partion 的， 也就是说多个 partion 数据都混在这个 table 目录下的数据里，也叫 sstable 数据。

```sql
CREATE TABLE orders (
    user_id bigint,
    order_id bigint,
    amount decimal,
    PRIMARY KEY (user_id, order_id)
)
```

user_id 是 Partition Key， order_id 是 Clustering Key。Clustering这里是聚族的意思。和 mysql 里的聚族索引一样，是主键。

user_id 通过token ring 决定了在哪个 vnode， 对应在哪个具体的节点上，  多条order 数据 有同一个 user_id ， 他们对应同一个 token， 数于同一个 partion（同一个 user_id）.

PRIMARY KEY (user_id, order_id) 其实就是联合主键， 同一个节点中，user_id, order_id 共同决定了一行数据。  这个节点因 partion 而负责存这个 userid 的数据，但是它不是 primary， 因为 Cassandra 是对等的，所以这里其实是一个副本，
如果该 keyspace 的 replica factor=3， 还有另外两个副本。写入的时候的Coordinator 会向所有副本节点发请求，同时写入。

Cassandra 的Coordinator 可以是任何节点， 不光读的时候需要(ES 读的用 cordinatoring node)， 写的时候也需要。 它找到所有 replica 节点， 同时发送写请求， 然后等到写策略的副本数回复就确认写成功，回答客户端了。

因为副本都是平等的，SimpleStrategy 就是 顺时针在 token ring 找 RF 个不同节点（不停的找vnode， 属于同一个 已经用过的 node 就跳过，Coordinator接着找）。NetworkTopologyStrategy 会考虑不同的 Data cener，还得考虑不同的机架。注意这里的token ring算法对所有表都一样，是集群level的， 不是表层级的，大家都是一样的，mongo的chunk分法每个collection可以不一样。

Commit Log 相当于 Hbase WAL， 先写入Commit Log ，然后写入Memtable， 相当于 Hbase MemStore。 当 Memtable 达到条件后，会 Flush 成 SSTable，相当于 HFile， 也是不可变的磁盘文件。也有Compaction 整理磁盘文件。

Seed Node 帮助新节点获得集群中其他节点的信息。是节点发现的引导入口，而不是集群控制节点。

### Cassandra 的 Consistency Level，读写都可以配：

| Consistency Level | 含义 |
| --- | --- |
| ONE | 一个副本确认 |
| TWO | 两个副本确认 |
| THREE | 三个副本确认 |
| QUORUM | 多数副本确认 |
| ALL | 所有副本确认 |
| LOCAL_QUORUM | 本地数据中心多数副本确认 |
| EACH_QUORUM | 每个数据中心多数副本确认 |

**R + W > RF 的意义：**这个公式是实现强一致性（Strong Consistency） 的核心条件。它保证了至少有一个节点同时参与了上次的写操作和当前的读操作。因此，读操作一定能读到最新写入的数据，避免了读到陈旧数据（Stale Data）的问题。

### Hinted Handoff、Read Repair、Anti-Entropy Repair 有什么区别？

**Hinted Handoff**、 当某个副本节点在写入时不可用（如宕机、网络故障）Coordinator 会将这次写入的数据作为“Hint（提示）”临时保存在本地（或其他可用节点）。一旦该节点恢复，Coordinator 会将 Hint 重放（Replay） 给它，完成数据补写。有时间窗口限制（默认 `max_hint_window_in_ms` 为3小时）。

**Read Repair（读修复）** 当读操作的一致性级别高于 ONE或LOCAL_ONE 时 ，Coordinator 会从多个副本读取数据，并比较它们的版本。如果发现某个副本的数据是旧的，会同步地将最新数据推送给它进行修复。该操作在前台执行，可能会阻塞当前的读请求。

**Anti-Entropy Repair（反熵修复）** 通过 `nodetool repair` 等工具手动触发，或作为后台定期维护任务这是一种全量或范围性的修复机制。它通过对比副本间的 Merkle Tree（默克尔树） 来高效地找出差异，然后流式传输（Stream） 差异数据，确保所有副本最终完全一致。这是修复长期不一致（如节点长时间宕机后）最可靠的手段

Cassandra 和 Hbase 一样，读磁盘文件都可以用Bloom Filter 来判断数据存不存在文件里。

Cassandra 默认使用 Murmur3Partitioner。它对 Partition Key 计算出一个 64位 的哈希值，其范围通常在 -2^63 到 2^63-1 之间，形成一个巨大的数字空间

