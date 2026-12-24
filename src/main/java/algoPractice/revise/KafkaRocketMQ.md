如果你用 Kafka 做 Flink 流处理、日志管道、高吞吐事件流，它仍然是首选。
但如果核心场景是电商/金融交易中的"本地 DB 操作 + 发消息"最终一致性，或需要"延迟消息"、"精细的消费重试"与 "死信治理"(死信是指消费端)，RocketMQ 的原生事务消息和 PushConsumer 托管模型会显著减少你自行搭建补偿框架的成本。

Kafka 以 Topic 的 Partition 为核心(RocketMQ 对应Topic-MessageQueue)，每个 Partition 是一个顺序追加的日志文件。 每个主 partition的 replica 里 有自己的 ISR（insync replica）， partition 分布在 broker 里。

RocketMQ 它 broker 级别就是主从模式，有点像 MongoDB 这种， Broker 下所有 Topic 消息统一写入 CommitLog（顺序写），同时为每个 Queue 维护 ConsumeQueue 作为索引，类似“主表 + 索引表”的结构。（CommitLog 加 ConsumeQueue 的存储结构）

此外 RocketMQ 有独立的 NameServer 做轻量路由，多个 NameServer 之间不需要相互同步数据。Broker 分别向每一个 NameServer 注册，因此每个 NameServer 都维护自己的一份路由信息，Broker 分 Master/Slave 角色，运维模型更接近传统数据库主从。

Kafka 有 Controller 角色来管理 Broker 注册、Partition Leader 选举和元数据， Controller Quorum 角色通过 Raft 维护集群元数据一致性，一般可以采用 3 个 Controller 节点组成 Quorum

Kafka `acks=0`， `acks=1` （partition leader），`acks=all` （所有 ISR 成员）

## Kafka 如何保证 Exactly Once？

正确的思路不是只开启 `enable.idempotence=true`。

还需要考虑：

1. Producer 的幂等性。
2. Producer 事务。
3. Consumer 的 read_committed。
4. Consumer Offset 与 Producer 输出消息的原子提交。
5. Consumer 业务处理及外部数据库的事务边界

```text
Kafka Broker A
    |
    +-- OrderTopic-Partition0
    |       |
    |       +-- 00000000000000000000.log
    |       +-- 00000000000000000000.index
    |
    +-- OrderTopic-Partition1
            |
            +-- 00000000000000000000.log
            +-- 00000000000000000000.index
```

```text
RocketMQ Broker A （读消息的时候 在 Queue 中读 QueueOffset ---》 ConsumeQueue 找 对应的 CommitLog Offset ---》 到CommitLog 找数据 。）
    |
    +-- CommitLog
    |      |
    |      +-- Message A1 (Topic A, Queue 0)
    |      +-- Message B1 (Topic B, Queue 0)
    |      +-- Message A2 (Topic A, Queue 1)
    |      +-- Message A3 (Topic A, Queue 0)
    |      +-- Message B2 (Topic B, Queue 1)
    |
    +-- ConsumeQueue
    |      |
    |      +-- Topic A
    |      |      +-- Queue 0
    |      |      +-- Queue 1
    |      |
    |      +-- Topic B
    |             +-- Queue 0
    |             +-- Queue 1
    |
    +-- IndexFile
           |
           +-- MessageKey / Time Index
```

- **ConsumeQueue：**主要服务于正常消费过程。
- **IndexFile：**主要服务于按照 Key、时间等维度查询消息。

kafka 的消息 key 用来分发消息到 partition，同一个 partition 可以保证顺序。 但是 RocketMQ的 message key 只是用来定位查询消息的。

4.x 自定义 `MessageQueueSelector`， 5.x 用`MessageGroup` 来分组消息。

## RocketMQ：

| 发送方式 | 说明 |
| --- | --- |
| 同步发送 | 发送消息后等待 Broker 响应 |
| 异步发送 | 发送后通过 Callback 获取结果 |
| 单向发送 | 发送后不等待响应 |
| 顺序发送 | 按照指定队列或消息组保证顺序 |

消费的时候 RocketMQ 4.x 的传统 Remoting SDK 使用 Queue 级别的负载均衡。这个和 kafka 机制差不多，同一个 groupid 下的不同 consumer 被分配到不同的 partition。

但是 RocketMQ 5.x 的 gRPC SDK 中，PushConsumer 和 SimpleConsumer 默认采用"消息粒度负载均衡", 同一个 Queue 内的不同消息可以分配给同一 Consumer Group 下的不同 Consumer。通过单条消息的确认机制和服务端锁定机制来实现这种分配，避免同一条消息被多个 Consumer 同时处理。

不过，如果有顺序消息，同一个 MessageGroup 仍然需要按照顺序串行处理。

### RocketMQ 5.x 主要有三种：

| Consumer | 使用方式 | 消费并发控制 | 主要场景 |
| --- | --- | --- | --- |
| PushConsumer | 注册 Listener，SDK 调用回调 | SDK 管理 | 普通业务消费 |
| SimpleConsumer | 主动 receive，处理后 ACK | 业务控制 | 需要精细控制消费流程.  //   `consumer.ack(message);` 可以向 主 broker 反馈消息。 这种消费客户端向 broker 反馈消息，所以能实现死信的让 broker 转到别的 topic |
| PullConsumer | 自己拉取消息并提交进度 | 业务控制 | 流处理框架等 |

RocketMQ 把广播消费作为一种明确的消费模式提供。kafka 可以用多个 groupid 来实现。

## RocketMQ 事务消息：

Producer 发送 Half Message---》Broker 存储消息，但暂时不允许 Consumer 消费。---》Producer 端本地 执行本地数据库事务 ---》成功则 commit RocketMQ 事务， 否则则ROLLBACK。

如果最后一步宕机了， 没有向 broker 发消息， broker 对半消息不知道怎么后续处理， 它会发起事务状态回查（Transaction Check）， Producer 在收到回查请求后，要根据业务状况决定怎么提交(回调函数逻辑)。

## Kafka 原生的事务场景：

```java
producer.initTransactions();
producer.beginTransaction();
// 发送消息
producer.send(record);

// 将 Consumer 的 Offset 也纳入事务
producer.sendOffsetsToTransaction(
    offsets,
    consumer.groupMetadata()
);
producer.commitTransaction();
```

Kafka 的事务可以保证 Kafka 内部消息和消费进度的原子性，但不等于 Kafka 能够直接将外部 MySQL 事务一起纳入同一个原子事务。 如果将`sendOffsetsToTransaction` 换成本地数据库事务操作，
按照数据库操作结果来决定`commitTransaction` 还是 `abortTransaction`， 正常情况是能处理，但是和RocketMQ相比，它没有事务状态回查机制，处理不了 producer 这边挂掉了情况，
可以自己实现在本地事务中也包含插入本地事务成功的事件数据。然后把这个数据通过监听 binlog 发送到 kafka ，但是还得有服务去处理这个状态数据。

## Kafka

`enable.idempotence=true`  Kafka 3.0 开始，Producer 幂等性默认开启。Kafka 4.x 也默认开启， 避免 Producer 重试造成重复写入，比如网络抖动没有收到 ACK，多次尝试。

Producer ID + Epoch（Producer 的世代编号，用于识别和隔离旧 Producer） + Sequence （消息批次的序列号）， kafka 会检查它来确认是否重复。 如果发送端业务上两次 send 同一个消息，Sequence会加 1 的，算不同的消息，不是重复。

`transactional.id=order-producer-001`， 如果显式配置了它， Kafka 会自动启用幂等性，不需要再单独开启idempotence。

| 配置 | 作用端 | 作用 |
| --- | --- | --- |
| `enable.idempotence` | Producer | 避免 Producer 重试造成重复写入 |
| `transactional.id` | Producer | 启用事务，并支持事务跨 Producer 会话恢复与隔离 |
| `isolation.level（read_committed）` | Consumer | 决定是否读取尚未提交或已经回滚的事务消息 |
| `enable.auto.commit` | Consumer | 控制是否自动提交消费 Offset |

## Flink checkpoint + kafka 的transaction 保证的 exactly once 语义：

条件和上面说的 exactly once 是一致的， 也就是 source的数据消费 和  处理结果的产出send 到 sink 都得是 Kafka。

producer 事务开启， 不断地把处理结果推送到 kafka， 当 jobmanager 发送 barrier 来触发 checkpoint 时， pipeline 每个处理节点都在自己收到 barrier event 后自己处理自己 snapshot，存到当前的 checkpoint 当中去。

- Source --》输入 Offset 保存到 Checkpoint
- Map / Filter / Window / Aggregate等 -----》 计算状态保存到 Checkpoint
- sink/producer ---> 将此前发送的消息全部Flush 确保 Broker 已收到， 接着执行Pre-commit。然后将事务的恢复信息存到Checkpoint

Checkpoint Coordinator 等待所有 snapshot 都好了，将Checkpoint标记为 COMPLETED， 通知 sink 该 checkpoint 对应的transaction提交。 如果在事务提交前挂了， 那么 checkpoint 中保存的事务信息就可以恢复重新提交，如果是
在Checkpoint 还没有标记COMPLETED之前挂， 那恢复到时候会回到上一个 checkpoint 点重新计算。 flink 恢复有时候要很长时间， 所以要求 kafak的 transaction.timeout.ms值要大。

**对齐 Alignment：** 一个算子的所有输入 Channel 都收到同一个 Checkpoint 的 Barrier。  注意， 如果一个 map只有一个逻辑输入，但有多个物理 Channel， 也是要等待所有 barrier 都到， 这样才能说明此 barrier 之前的数据都处理了，才能做 snapshot。

Flink job 中如果 source 是 kafka， 但是 sink 是 mysql， 用MySQL XA Sink 也能完成 exactly once 语义。（XA 不是两个英文单词的缩写，是分布式事务协调的标准接口，2PC 是它常用的事务提交协议）

**mysql 得满足条件：**

1. 事务能被提交或者取消，同时要保留在待决议状态，可以被恢复，也就是 connection 丢失后，未提交的事务不能被回滚掉，客户端恢复后能关联上并恢复。
2. 要支持多个这中待决议状态的事务

```java
MysqlXADataSource xaDataSource =
    new MysqlXADataSource();

xaDataSource.setUrl(
    "jdbc:mysql://localhost:3306/test"
);
xaDataSource.setUser("root");
xaDataSource.setPassword("password");
```

```text
Checkpoint Barrier 到达
        |
        ↓
当前事务停止写入
        |
        ↓
XA END + XA PREPARE
        |
        ↓
开启下一笔 XA Transaction （Transaction rotation）
        |
        ↓
将 XID 和 Checkpoint ID 保存到 Flink State
        |
        ↓
JobManager 通知 Checkpoint 完成
        |
        ↓
XA COMMIT
```

2PC 在这里可以理解为 不管是 mysql 还是 kafka 本身也好， 第一阶段 你得告诉标的要准备，并且标的要回答没有问题。 第二阶段才会正式的 commit。

