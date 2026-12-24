### 场景：你的 SKU 数据管理重写了监听让缓存失效。如果在高并发下发生缓存击穿（热点 SKU 刚好过期，海量请求直接打到 Cassandra），你在代码层面和架构层面怎么防御？如何用本地 LRU 做第一层防线？

```text
[海量并发请求]
      │
      ▼
1. 本地 JVM 缓存 (Caffeine LRU) ─── 挡掉 90% 的重复热点流量 (单机内存级，微秒响应)
      │
      ▼
2. 集中式主缓存 (Redis) ────────── 挡掉绝大多数普通流量，并且由 Kafka 主动加载更新
      │
      ▼
3. SingleFlight (数据库前过滤) ───── 突破前两层的“漏网之鱼”，在此做单机进程内的“合并同类项”
      │
      ▼
4. Cassandra 限流 (数据库层面) ──── 最后的钢铁防线，无差别 Fail-Fast 保护数据库不宕机
      │
      ▼
[Cassandra 数据库]
```

### Caffeine 热点数据， redis 热点和非热点数据。  这里如果 sku 更改， 主动 set 更改 redis 缓存数据， 然后再让 LRU 从 redis 更新数据。

### SingleFlight 是为了防止 LRU 和 Redis 都被击穿，如冷门 sku 突破爆发天量查询。 这里按 sku id 合并， 每个 sku id 只允许一个请求去查数据库。入队其他请求。得到请求分享。

### SingleFlight 存在的意义是局部少量 sku 限流后，不会影响数据库。不然少量 sku 能影响其他 sku 的访问

### Cassandra 限流，最后保障， 大量不同 sku 的大量击穿保护。

```java
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;

public class SingleFlight {
    // 独木桥注册表：Key 是 SKU ID，Value 是正在执行的数据库查询任务
    private final ConcurrentHashMap<String, FutureTask<String>> registry = new ConcurrentHashMap<>();

    public String execute(String key, Callable<String> databaseQuery) throws Exception {
        // 1. 准备一个包装了数据库查询的 FutureTask
        FutureTask<String> newTask = new FutureTask<>(databaseQuery);
        
        // 2. 原子操作：尝试把任务塞进注册表
        // 如果 key 不存在，返回 null，并把 newTask 塞进去（代表我抢到了独木桥）
        // 如果 key 已存在，返回里面已经存在的那个旧任务（代表别人抢到了，我没抢到）
        FutureTask<String> existingTask = registry.putIfAbsent(key, newTask);

        if (existingTask == null) {
            // 情况 A：我是第一个来的，由我真正去查数据库
            try {
                newTask.run(); // 真正触发 Callable（查数据库）
                return newTask.get(); // 拿到结果
            } finally {
                // 查完了，立刻把桥拆了，释放内存，方便下一个周期的请求进来
                registry.remove(key);
            }
        } else {
            // 情况 B：我是后面来的，我不需要查数据库，原地等待抢到桥的那个兄弟把结果带回来
            // 这就是“多路复用”，大家共享同一个返回值
            return existingTask.get(); 
        }
    }
}
```

caffeine 设置一个最大容量，比如 `maximumSize(10000)`（内存里只准存 1 万个 SKU）。它通过底层极其强悍的 W-TinyLFU 算法，自己进行“高频无意识筛选”。

Count-Min Sketch（四级草图计数器） 是独立计数访问次数，ttl 过期了数据不在了， 但是计数还在，重新加载后访问权重还是在的，不用担心重新计算再平衡。

虽然保留了 count 次数，但是如果数据真的冷下来，它会不定期暴力除一个数，多次以后就降下来了。持续热门的会被新流量增加回去。 

**缓存击穿**是热点key 在缓存中miss了，只能查db。 就用SingleFlight限制同一个key 同时查db， 同一个key 只允许一个查， 其他线程等这个further get 结果。 
这样即使有很多QPS， 分成不同的key只一个qps后，整体量就下来了。 

**缓存雪崩**是redis 崩了，或者大批量key同时失效了（ttl时间 base+随机性值，不会同时失效），这样所有流量都查db。

**缓存穿透**是指用户请求的数据在缓存中不存在即没有命中，同时在数据库中也不存在，导致用户每次请求该数据都要去数据库中查询一遍，然后返回空。可以用布隆过滤器 ，或者把这种空数据也缓存（`withAllowNullValues()`）。

caffeine 作用是快， 没有序列化本地jvm访问， 能抵挡50万qps，支持大量qps， 还有就是防止redis 挂了造成的雪崩，redis 需要有备份standby node（主从）。

`ConcurrentHashMap` 的 `putIfAbsent` 天然有合并过个同时请求的key的作用。

### Redis 重入锁：

1. `SET key value EX 86400 NX` 只能存储简单的 Key-Value，如果同一个线程再次执行该命令，由于 Key 已存在，NX（Not Exists）条件会失败，导致同线程死锁， 不能实现重入锁。

2. 可重入锁的数据结构设计（Hash 结构）

   Redis 中最好的数据结构是 Hash：

   ```text
   Key (锁名称): secskill:lock:goods_1001
   Field (线程唯一标识): UUID:ThreadID（例如 8f2a1b-3:101）
   Value (重入次数): 1（重入一次加 1，释放一次减 1，减到 0 时删除 Key）
   ```

3. Lua 脚本 保证原子性， 对 hash 结构的操作，比如 判断Key 和 field 存不存在， value 加 1 ，放在 lua 脚本。

4. Redisson RLock 的重入锁实现的优势。

   - 4.1 支持重入
   - 4.2 Watchdog 自动续期（默认 30s 锁，后台每 10s 定时任务自动续期）， 如果客户端挂掉， Watchdog不续期自动删除（30 秒后自动超时释放）。
   - 4.3 防止误删 校验 `UUID:ThreadID`，只能释放自己持有的锁
   - 4.4 支持异步锁 `RLockAsync`、读写锁 `RReadWriteLock`、信号量 `RSemaphore`
   - 4.5 不用自己写代码维护没有抢到锁后的自旋抢锁（空耗 cpu）。基于 Redis Pub/Sub 发布订阅机制，无锁等待，性能极高
   - 4.6 消除因为 master slave 没有同步好，master 挂掉导致双持锁问题。 提供 `RedLock` 红锁算法 / `MultiLock` 解决主从异步同步问题

   > **注意：**Redis Pub/Sub 发布订阅机制 指的是 Redis channel，subscribe 一个 key 后， 服务端发现如果没有这个 channel，就会新建, Redis在全局有个 hash 表（不是自身的 hash 数据结构， 不会遵守普通的被剔除或者过期），key 就是 channel 的名称， value 是链表（Linked List），链表中保存了所有当前正在订阅这个 Channel 的客户端（Client 结构体）指针。当要发送消息时，把消息写进链表上每个 Client的输出缓冲区（Output Buffer），由 redis 发送给客户端。这就实现了消息广播。

   Redis 的 List 就是一种双向链表,它也可以看作是一个双端队列， 所以能轻松实现 Queue 和 Stack。

   Queue 用`LPUSH`（从左边压入） + `BRPOP`（从右边阻塞弹出）。 `LPUSH`（从左边压入） + `LPOP`（从左边弹出）。 有点像 `ArrayDeque`， 不过`ArrayDeque`用了双指针，可以是 Queue 和 Stack。

   Redis基本结构： String ,List , Set, ZSET, Hash, BitMap, HyperLogLog 还有其他高级结构：

   - GEO ，基于 ZSET（Sorted Set）实现，两点距离计算
   - Stream， 支持 kafka 这种 consumerGroup，Ack 机制， 不过大家仍然选 kafka 等
   - JSON，
   - Time Series (时序数据），
   - Vector Set (向量集)

5. 代码片段

#### 5.1 . lua

```java
String result = jedis.set(lockKey, requestId, "NX", "EX", 30);
String luaScript = 
        "if redis.call('get', KEYS[1]) == ARGV[1] then " +
        "   return redis.call('del', KEYS[1]) " +
        "else " +
        "   return 0 " +
        "end";
jedis.eval(luaScript, Collections.singletonList(lockKey), Collections.singletonList(requestId));
```

#### 5.2 RLock

```java
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

@Service
public class RedissonSeckillService {

    @Autowired
    private RedissonClient redissonClient;

    public void seckillOrderRedisson(String goodsId) {
        String lockKey = "secskill:lock:" + goodsId;
        
        // 1. 获取锁对象 (基于 Hash + Lua 实现的可重入锁)
        RLock lock = redissonClient.getLock(lockKey);

        try {
            // 2. 尝试获取锁：
            // waitTime = 3 秒（最多等待 3 秒，期间利用 Redis Pub/Sub 挂起等待唤醒，不拉高 CPU）
            // leaseTime = -1（不写死的租约时间，开启 Watchdog 看门狗自动续期，默认 30 秒周期性续期）
            boolean isLocked = lock.tryLock(3, -1, TimeUnit.SECONDS);

            if (isLocked) {
                try {
                    // 3. 执行核心秒杀逻辑
                    // （即使这里方法内部再调用一个需要同 key 锁的方法，也会凭借可重入性直接通过）
                    doSeckillLogicWithReentrant(goodsId);
                } finally {
                    // 4. 释放锁：只有持有锁的线程才能释放，且会自动递减重入次数
                    if (lock.isHeldByCurrentThread()) {
                        lock.unlock();
                    }
                }
            } else {
                // 等待 3 秒仍未抢到锁，触发秒杀限流/降级
                throw new RuntimeException("秒杀太火爆了，排队失败！");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("系统中断异常");
        }
    }

    // 验证可重入性
    private void doSeckillLogicWithReentrant(String goodsId) {
        String lockKey = "secskill:lock:" + goodsId;
        RLock reentrantLock = redissonClient.getLock(lockKey);
        
        // 同一线程再次加锁，无需等待，直接成功（重入计数器 Count 从 1 变成 2）
        reentrantLock.lock();
        try {
            System.out.println("成功重入锁，执行子业务...");
        } finally {
            reentrantLock.unlock(); // Count 减为 1，锁依然不释放，直到最外层 unlock()
        }
    }
}
```

#### 5.3 RReadWriteLock

```java
import org.redisson.api.RReadWriteLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

@Service
public class ProductDetailService {

    @Autowired
    private RedissonClient redissonClient;

    // 1. 读操作：并发读取商品信息/缓存（读读共享）
    public String getProductDetail(String goodsId) {
        RReadWriteLock rwLock = redissonClient.getReadWriteLock("rw:lock:goods:" + goodsId);
        // 获取读锁
        rwLock.readLock().lock();
        try {
            // 执行读业务（如查 Redis 缓存或 DB）
            return "商品详情数据";
        } finally {
            rwLock.readLock().unlock();
        }
    }

    // 2. 写操作：秒杀结束更新库存/商品上架（写写互斥，读写互斥）
    public void updateProductDetail(String goodsId) {
        RReadWriteLock rwLock = redissonClient.getReadWriteLock("rw:lock:goods:" + goodsId);
        // 获取写锁
        rwLock.writeLock().lock();
        try {
            // 执行写业务（如更新 DB 并淘汰缓存）
        } finally {
            rwLock.writeLock().unlock();
        }
    }
}
```

#### 5.4 RSemaphore  信号量

```java
import org.redisson.api.RSemaphore;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

@Service
public class SeckillLimitService {

    @Autowired
    private RedissonClient redissonClient;

    // 系统初始化：设置商品秒杀许可数（例如 100 个配额）
    public void initSeckillQuota(String goodsId, int totalQuota) {
        RSemaphore semaphore = redissonClient.getSemaphore("seckill:quota:" + goodsId);
        semaphore.trySetPermits(totalQuota); // 初始化信号量为 100
    }

    // 秒杀请求到来时抢夺信号量
    public boolean enterSeckillQueue(String goodsId) {
        RSemaphore semaphore = redissonClient.getSemaphore("seckill:quota:" + goodsId);

        try {
            // 尝试在 500ms 内获取 1 个配额，拿不到说明秒杀已被抢光
            boolean acquired = semaphore.tryAcquire(1, 500, TimeUnit.MILLISECONDS);
            if (acquired) {
                // 成功抢到配额！放行进入后续订单生成流程
                return true;
            } else {
                // 配额耗尽或超时，直接拒绝请求
                return false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
```

#### 5.5 异步锁 RLockAsync

```java
import org.redisson.api.RFuture;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

@Service
public class AsyncSeckillService {

    @Autowired
    private RedissonClient redissonClient;

    public void processSeckillAsync(String goodsId) {
        RLock lock = redissonClient.getLock("secskill:lock:" + goodsId);

        // 异步尝试获取锁（返回 RFuture，当前线程立刻返回，绝不阻塞）
        RFuture<Boolean> future = lock.tryLockAsync(3, -1, TimeUnit.SECONDS);

        // 绑定异步回调
        future.whenComplete((isLocked, exception) -> {
            if (exception != null) {
                System.err.println("获取锁发生异常: " + exception.getMessage());
                return;
            }

            if (isLocked) {
                try {
                    // 在回调线程池中异步执行核心业务
                    System.out.println(Thread.currentThread().getName() + " 异步获取锁成功，开始扣减...");
                } finally {
                    // 异步释放锁
                    lock.unlockAsync();
                }
            } else {
                System.out.println("异步获取锁超时，请求降级");
            }
        });
    }
}
```

#### 5.6 RMultilock

（自动多节点协调 ，不需要 hastag {}在不同 key 里找相同部分路由到统一个 node)。场景： 杀系统中需要同时锁住多个资源，比如套餐秒杀，需要同时锁住“手机”和“耳机”两个商品

```java
// 如果没有用 Hash Tag，红锁/联锁会分别去各自所在的 Slot 节点加锁（Redisson 客户端帮我们做了多节点协调）
RLock lock1 = redissonClient.getLock("secskill:lock:goods_1001");
RLock lock2 = redissonClient.getLock("secskill:lock:goods_1002");

// 将多个锁合并为一个大锁，同时成功才算成功
RLock multiLock = redissonClient.getMultiLock(lock1, lock2);
multiLock.lock();
```

```text
######################################################################## -------------- ###############################################################
########################################################################  SingleFlight ################################################################
######################################################################## -------------- ###############################################################
```

```java
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

public class SingleFlight {
    // 存放正在进行的请求 Task
    private final ConcurrentHashMap<String, CompletableFuture<Object>> futures = new ConcurrentHashMap<>();

    @SuppressWarnings("unchecked")
    public <T> T execute(String key, Supplier<T> dbLoader) {
        // 利用 computeIfAbsent 的原子性：同一时间对于相同的 key，dbLoader 只会被封装并放入一次
        CompletableFuture<Object> future = futures.computeIfAbsent(key, k -> {
            CompletableFuture<Object> newFuture = new CompletableFuture<>();
            // 异步或同步执行真正的加载逻辑
            try {
                T result = dbLoader.get();
                newFuture.complete(result);
            } catch (Throwable t) {
                newFuture.completeExceptionally(t);
            }
            return newFuture;
        });

        try {
            // 所有等待该 key 的线程都会阻塞在 future.get() 上，共享同一个返回值
            return (T) future.get();
        } catch (Exception e) {
            throw new RuntimeException("SingleFlight execution failed", e);
        } finally {
            // 执行完毕后，及时移除 key，确保下一次过期的请求能重新触发加载
            futures.remove(key, future);
        }
    }
}
```

```java
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface SingleFlightCache {
    String key(); // 支持 SpEL 表达式，如 'user:' + #id
    int expireSeconds() default 60;
}
```

```java
@Aspect
@Component
public class SingleFlightAspect {

    @Autowired
    private RedisTemplate<String, Object> redisTemplate;

    @Autowired
    private Cache<String, Object> caffeineCache; // 本地 Caffeine 实例

    private final SingleFlight singleFlight = new SingleFlight();

    @Around("@annotation(sfCache)")
    public Object around(ProceedingJoinPoint joinPoint, SingleFlightCache sfCache) throws Throwable {
        // 1. 解析 SpEL 获取动态 Key
        String key = parseSpEL(joinPoint, sfCache.key());

        // 2. 查询 L1 缓存 (Caffeine)
        Object value = caffeineCache.getIfPresent(key);
        if (value != null) {
            return value;
        }

        // 3. 查询 L2 缓存 (Redis)
        value = redisTemplate.opsForValue().get(key);
        if (value != null) {
            caffeineCache.put(key, value); // 补写 L1
            return value;
        }

        // 4. L1/L2 均 Miss，触发 SingleFlight 合并并发请求去查 DB/执行原方法
        value = singleFlight.execute(key, () -> {
            try {
                // 双重检查（Double-Check）：防止前一个线程刚回写完缓存，后续拿到 SingleFlight 锁的线程重复查 DB
                Object reCheck = redisTemplate.opsForValue().get(key);
                if (reCheck != null) {
                    return reCheck;
                }

                // 执行真正的 Service 方法（如查数据库）
                Object dbResult = joinPoint.proceed();

                if (dbResult != null) {
                    // 回写 Redis 与 Caffeine
                    redisTemplate.opsForValue().set(key, dbResult, sfCache.expireSeconds(), TimeUnit.SECONDS);
                    caffeineCache.put(key, dbResult);
                }
                return dbResult;
            } catch (Throwable e) {
                throw new RuntimeException(e);
            }
        });

        return value;
    }

    private String parseSpEL(ProceedingJoinPoint joinPoint, String spelStr) {
        // 标准 Spring SpEL 解析逻辑 (此处略)
        return spelStr; 
    }
}
```

```java
@Service
public class UserService {

    // 当 1000 个并发请求同时调用 getUserById(101) 时：
    // 切面会先查 Caffeine/Redis；若失效，SingleFlight 保证 proceed() (查 DB) 只被触发 1 次！
    // 剩下的 999 个请求会挂起等待，直接共享这 1 次查 DB 的结果并返回。
    @SingleFlightCache(key = "'user:' + #id", expireSeconds = 120)
    public UserVO getUserById(Long id) {
        return userMapper.selectById(id); // 真正查 DB
    }
}
```
