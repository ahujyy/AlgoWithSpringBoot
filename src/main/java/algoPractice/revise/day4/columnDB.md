这就是为什么现在的架构设计里，前台在线高并发走 Key-Value（HBase/Cassandra）或跳表，
后续的复杂范围过滤和统计直接通过 CDC（数据实时同步）甩给 ClickHouse 或 Doris

我们可以从以下三个极其硬核的底层设计差异，来看看为什么前台在线高并发绝对不能走 ClickHouse 或 Doris。

## 1. 致命痛点：高频小 I/O 与并发锁（并发上限的区别）

前台高并发（比如电商商品详情页、用户订单列表）的特点是：高并发（QPS 几万到几十万）、单次查询量极小（每次只查 1 条或几条记录）。

### HBase / Cassandra / 跳表（高并发之王）：

它们的架构是为“高频小 I/O”设计的。

比如 HBase 的一行 KV 数据，或者内存跳表里的一个节点，体积非常小。

由于是行存或哈希分片，高并发进来时，线程之间互不干扰。

这就好比火车站有 10000 个极其简易的打卡闸机，每个人刷一下（拿一条 KV）就走，一秒钟能过几十万人。

### ClickHouse / Doris（高并发废柴）：

它们的底层是为“低并发、大吞吐”设计的。

ClickHouse 的内部线程模型非常霸道，当你提交一个查询时，它为了追求极速，会瞬间把 CPU 的所有核心（比如 32 核或 64 核）全部调动起来，合力去切碎和计算这一个查询。

如果你的系统 QPS 只有几十，ClickHouse 可以跑得飞快。

但如果前台几万个并发同时涌入，ClickHouse 会试图为每个查询都分配所有 CPU 核心，CPU 会因为疯狂的线程上下文切换（Context Switch）和锁争用在一瞬间被直接卡死（100% 满载，但所有查询全部超时）。

ClickHouse 官方甚至直接推荐：单机 QPS 最好控制在 100 左右。

## 2. 写入机制的冲突：高频实时写入 vs 批量攒批写入

前台业务不仅有“读”，还有极其高频的“单条实时写”（比如用户疯狂下单、改库存）。

### HBase / Cassandra 的写入（LSM-Tree 架构）：

新订单进来时，HBase 只是把这一条数据追加（Append）到内存（MemStore）和预写日志（WAL）里。

这种“无锁追加”的速度极快，来一条接一条，完全不怕高频并发写。

### ClickHouse / Doris 的写入机制：

列式存储最怕的就是一条一条零散地写。

因为它是把每一列存成独立的文件，如果你下一单它写一次，它就必须把 `timestamp.bin`、`sku_id.bin`、`price.bin` 等几十个文件同时打开，往文件末尾追加几个字节，然后关闭文件。

高频小写入会导致磁盘上产生无数个极其微小的文件碎片（Part）。

ClickHouse 后台的合并线程（Merge Thread）会因为来不及合并这些碎片而直接崩溃，报错 `Too many parts` 并拒绝写入。

ClickHouse 的正确写入姿势：必须在外面用 Kafka 或者是内存攒批（Batching），比如凑够 1 万条订单，或者每隔 5 秒钟，才轰轰烈烈地往 ClickHouse 里“批量成块”写入一次。

这显然无法满足前台用户下单后立刻要看到订单的“实时性”要求。

## 3. 数据存储粒度：多列拼接的代价

前台业务通常需要展示“完整的行”（比如用户点开订单详情，要看到时间、商品、价格、地址、快递单号等几十个字段）。

### HBase / Cassandra：

直接定位到这一行，顺着指针把这一整行（或者一整个列族）打包带走，磁盘一次顺序 I/O 搞定。

### ClickHouse / Doris：

如果你要查包含 30 个字段的完整订单，由于这 30 个字段散落在 30 个不同的物理文件里。

ClickHouse 不得不把这 30 个文件全部打开，根据 `Row ID` 把这 30 个碎片在内存里拼凑成一整行。

这种操作叫做 “大宽表点查拼接”，会产生严重的随机磁盘 I/O 读写，性能反而会发生断崖式下跌。

## 场景：在 SKU 数据管理从 MySQL 迁移到 Cassandra / HBase 的长宽表后，需要在没有二级索引的内存块中快速定位某个特定范围的时间戳订单。你会如何利用二分查找或跳表（SkipList）实现？

> 题目意思是说 sku 主表 里面带有订单信息， sku rowkey ---》 sku 属性， sku rowkey---》订单号，
> sku rowkey---》时间戳， 等等， 没有二级查询索引，不好过滤。（以前 fds 就是用 es 来建立hbase rowkey 索引）

既然两个都能达到 $O(\log N)$，在这个 SKU 内存块场景下，我们该怎么选？

**方案 A：**如果内存块是用“数组（ArrayList）”存储的 ➡️ 选二分查找**优势：**纯数组存储极其紧凑，没有链表指针的额外内存开销。

直接利用 `Arrays.binarySearch()`，在常数项上比跳表快，且省内存。

**劣势：**如果这个 SKU 的订单还在不断实时并发写入，数组插入新元素需要整体往后挪数据（$O(N)$ 插入开销），高频并发写入时会直接卡死。

**方案 B：**如果内存块需要频繁并发写入 ➡️ 选跳表（`ConcurrentSkipListMap`）**优势：**跳表是天生对高并发极其友好的数据结构（JDK 里的 `ConcurrentSkipListMap` 实现了完全无锁的并发安全）。

当新订单源源不断进来时，跳表插入新节点只需要修改指针（$O(\log N)$ 的插入开销），性能极其恐怖。

**劣势：**每个节点都要带着好几个 Level 的 next 指针，比较吃内存。

### 跳表例子：

```java
import java.util.Random;

public class MiniSkipList {

    // 跳表节点的定义
    static class Node {
        int timestamp;      // 排序的关键字：时间戳
        String orderId;     // 携带的业务数据：订单ID
        Node next;          // 当前层向右的指针
        Node down;          // 跨层向下的指针

        public Node(int timestamp, String orderId) {
            this.timestamp = timestamp;
            this.orderId = orderId;
        }
    }

    private Node head;     // 跳表左上角的头节点（最顶层电梯的起点）
    private final Random random = new Random();

    public MiniSkipList() {
        // 初始化时，只有一层，且头节点是一个负无穷的哨兵
        head = new Node(Integer.MIN_VALUE, "HEAD");
    }

    /**
     * 【核心方法】：查找特定时间戳的订单
     */
    public String search(int targetTimestamp) {
        Node p = head; // 从左上角的最高层起点出发

        while (p != null) {
            // 1. 如果右边的节点不为空，且右边的时间戳小于等于目标，就尽情向右“跳”
            while (p.next != null && p.next.timestamp <= targetTimestamp) {
                p = p.next;
            }

            // 2. 检查当前位置是否正好命中目标
            if (p.timestamp == targetTimestamp) {
                return p.orderId;
            }

            // 3. 如果右边没路了（或者右边太大了），就坐电梯“向下”一层
            p = p.down;
        }
        return null; // 找遍了所有层，彻底没找到
    }

    /**
     * 【辅助方法】：向跳表中插入数据（带随机层高）
     */
    public void insert(int timestamp, String orderId) {
        // 为了保持博客篇幅，这里给出一个直观的模拟插入伪逻辑：
        // 1. 先用 search 思想找到原始链表（Level 1）的插入位置
        // 2. 像掷硬币一样随机决定这个新节点可以往上“提拔”几层（50%概率升一层）
        // 3. 将新节点织入对应的层级指针中

        // 工业级落地方案：直接使用 Java 自带的 ConcurrentSkipListMap！
    }

    // ========= 测试跑一下 =========
    public static void main(String[] args) {
        MiniSkipList skipList = new MiniSkipList();

        // 模拟手动构建一个 3 层的跳表（对应上面的医院例子）
        Node n10_3 = new Node(10, "Order_A");
        Node n50_3 = new Node(50, "Order_C");

        Node n10_2 = new Node(10, "Order_A");
        Node n30_2 = new Node(30, "Order_B");
        Node n50_2 = new Node(50, "Order_C");
        Node n70_2 = new Node(70, "Order_D");

        Node n10_1 = new Node(10, "Order_A");
        Node n20_1 = new Node(20, "Order_E");
        Node n30_1 = new Node(30, "Order_B");
        Node n40_1 = new Node(40, "Order_F");
        Node n50_1 = new Node(50, "Order_C");
        Node n60_1 = new Node(60, "Order_G");
        Node n70_1 = new Node(70, "Order_D");

        // 织网：纵向 down 指针关联
        n10_3.down = n10_2; n50_3.down = n50_2;
        n10_2.down = n10_1; n30_2.down = n30_1; n50_2.down = n50_1; n70_2.down = n70_1;

        // 织网：横向 next 指针关联
        skipList.head.next = n10_3; n10_3.next = n50_3; // Level 3 顶层

        Node head_2 = new Node(Integer.MIN_VALUE, "HEAD");
        skipList.head.down = head_2;
        head_2.next = n10_2; n10_2.next = n30_2; n30_2.next = n50_2; n50_2.next = n70_2; // Level 2 中层

        Node head_1 = new Node(Integer.MIN_VALUE, "HEAD");
        head_2.down = head_1;
        head_1.next = n10_1; n10_1.next = n20_1; n20_1.next = n30_1; // ... Level 1 底层全部有序串联

        // 执行高效率查找
        System.out.println("开始查找时间戳 30 的订单...");
        String result = skipList.search(30);
        System.out.println("查找结果，订单ID为: " + result); // 输出 Order_B
    }
}
```

### 跳表插入

```java
import java.util.Random;

public class MiniSkipList {

    static class Node {
        int timestamp;
        String orderId;
        Node next;
        Node down;

        public Node(int timestamp, String orderId) {
            this.timestamp = timestamp;
            this.orderId = orderId;
        }
    }

    private Node head;
    private final Random random = new Random();
    private int currentMaxLevel = 1; // 当前跳表一共有多少层

    public MiniSkipList() {
        head = new Node(Integer.MIN_VALUE, "HEAD");
    }

    /**
     * 【核心补全】：动态插入节点
     */
    public void insert(int timestamp, String orderId) {
        // 1. 掷硬币决定这个新节点的高度（晋升机制）
        int k = 1;
        while (random.nextDouble() < 0.5) { // 50% 的概率升一层
            k++;
        }

        // 2. 如果随机出来的层数 k 大于目前跳表的最大高度，我们需要强行“盖新楼”
        // 也就是在上面多建几层头节点 head
        while (k > currentMaxLevel) {
            Node newHead = new Node(Integer.MIN_VALUE, "HEAD");
            newHead.down = head; // 新头节点向下指向老头节点
            head = newHead;      // 全局头节点切换到最高层
            currentMaxLevel++;
        }

        // 3. 开始执行插入。由于插入是“多层垂直串联”的，我们需要一个变量来关联上下层的新节点
        Node lastNewNode = null;
        Node p = head; // 依然从左上角最高层出发
        int currentLevel = currentMaxLevel;

        while (p != null) {
            // 往右荡，直到找到“刚好小于新时间戳”的那个格子的边缘
            while (p.next != null && p.next.timestamp < timestamp) {
                p = p.next;
            }

            // 如果当前层级（currentLevel）小于等于我们随机出来的层高 k，说明这一层该有新节点
            if (currentLevel <= k) {
                Node newNode = new Node(timestamp, orderId);

                // 横向织网：把新节点塞进当前层的链表中
                newNode.next = p.next;
                p.next = newNode;

                // 纵向织网：如果上一层也建了新节点，让上一层的新节点向下（down）指向当前层的新节点
                if (lastNewNode != null) {
                    lastNewNode.down = newNode;
                }
                lastNewNode = newNode; // 记录下来，留给下一层用
            }

            // 掉头向下，去下一层继续重复这个织网过程
            p = p.down;
            currentLevel--;
        }
    }
}
```

