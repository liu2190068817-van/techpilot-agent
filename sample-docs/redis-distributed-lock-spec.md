# Redis 与分布式锁研发规范（交易研发组）

## 1. 分布式锁基础规范
核心交易链路（订单创建、库存扣减、优惠券核销）必须使用 Redisson 分布式锁，禁止手写裸 `SETNX + EXPIRE` 组合，避免非原子操作导致死锁。

- 默认开启 Redisson WatchDog 看门狗自动续期机制，默认 `lockWatchdogTimeout = 30000ms`（30 秒），每 10 秒自动续期一次。
- **严禁**对耗时不可控的业务显式设置小于 10 秒的 `leaseTime`，因为显式传入 `leaseTime` 会直接关闭看门狗续期。
- 锁 Key 命名规范：`lock:{service}:{bizType}:{bizId}`，例如 `lock:order:create:20261229001`。

## 2. 错误码 ERR_REDIS_LOCK_TIMEOUT 排查手册
错误码 `ERR_REDIS_LOCK_TIMEOUT` 表示业务线程在规定等待时间（默认 `waitTime = 3000ms`）内未能获取到分布式锁，或持有锁期间因 GC/慢 SQL 导致锁意外释放。

排查步骤：
1. 检查 Redis 慢查询日志（`SLOWLOG GET 20`），确认是否存在大 Key（单 Key 超过 10KB 或集合元素超过 5000）阻塞单线程。
2. 检查持有锁的业务方法内部是否嵌套了外部 RPC 同步调用；规范要求分布式锁粒度必须最小化，**严禁在锁内调用第三方支付或短信接口**。
3. 检查应用 JVM Full GC 停顿时间：若 STW 超过 30 秒，会导致看门狗续期线程停滞，触发锁提前失效。
4. 应急处置：若 `order-service` 持续触发 `ERR_REDIS_LOCK_TIMEOUT` 且错误率超过 2%，需立即按 P1 级故障建单，并临时调大 `techpilot.lock.wait-ms` 至 5000ms 观察，同时联系交易核心组排查热点 SKU。

## 3. 缓存击穿与穿透防护
- 热点数据必须配置逻辑过期或互斥锁重建，缓存空对象 TTL 统一设置为 60 秒，防止缓存穿透打垮 MySQL。
- 批量查询必须使用 Pipeline 或 `MGET`，单次批量 Key 数量上限为 200 个。
