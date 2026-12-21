package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.Result;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.utils.RedisIdWork;
import com.hmdp.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.annotation.Resource;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Slf4j
@Service
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder> implements IVoucherOrderService {
    private static final String STREAM = "stream.orders";
    private static final String GROUP = "g1";
    private static final DefaultRedisScript<Long> SECKILL_SCRIPT = new DefaultRedisScript<>();

    static {
        SECKILL_SCRIPT.setLocation(new ClassPathResource("seckill.lua"));
        SECKILL_SCRIPT.setResultType(Long.class);
    }

    @Resource
    private RedisIdWork redisIdWork;
    @Resource
    private RedissonClient redissonClient;
    @Resource
    private StringRedisTemplate stringRedisTemplate;
    @Resource
    private VoucherOrderTransactionService transactionService;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    @Value("${seckill.consumer-name:${spring.application.name:hmdp}-${server.port:8081}-${COMPUTERNAME:${HOSTNAME:local}}}")
    private String consumer;
    private volatile boolean running = true;

    @PostConstruct
    private void init() {
        // Create the stream and group if they do not exist.
        try {
            stringRedisTemplate.execute((RedisCallback<String>) connection ->
                    connection.streamCommands().xGroupCreate(bytes(STREAM), GROUP, ReadOffset.from("0"), true));
        } catch (RuntimeException e) {
            Throwable cause = e;
            while (cause.getCause() != null) {
                cause = cause.getCause();
            }
            if (cause.getMessage() == null || !cause.getMessage().contains("BUSYGROUP")) {
                throw e;
            }
        }
        executor.submit(this::consumeOrders);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private void consumeOrders() {
        boolean pending = true;
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                List<MapRecord<String, Object, Object>> records = stringRedisTemplate.opsForStream().read(
                        Consumer.from(GROUP, consumer),
                        pending ? StreamReadOptions.empty().count(1)
                                : StreamReadOptions.empty().count(1).block(Duration.ofSeconds(2)),
                        StreamOffset.create(STREAM, pending ? ReadOffset.from("0") : ReadOffset.lastConsumed()));
                if (records == null || records.isEmpty()) {
                    pending = false;
                    continue;
                }
                MapRecord<String, Object, Object> record = records.get(0);
                VoucherOrder order = BeanUtil.fillBeanWithMap(record.getValue(), new VoucherOrder(), true);
                createVoucherOrder(order);
                stringRedisTemplate.opsForStream().acknowledge(STREAM, GROUP, record.getId());
            } catch (Exception e) {
                if (!running) {
                    break;
                }
                log.error("处理秒杀订单失败", e);
                pending = true;
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    @PreDestroy
    private void shutdown() {
        running = false;
        executor.shutdownNow();
    }

    private void createVoucherOrder(VoucherOrder order) {
        // The consumer runs on a different thread from the HTTP request.
        RLock lock = redissonClient.getLock("lock:order:" + order.getUserId());
        if (!lock.tryLock()) {
            throw new IllegalStateException("用户订单锁获取失败，请重试");
        }
        try {
            transactionService.createOrder(order);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Result seckillVoucher(Long voucherId) {
        Long userId = UserHolder.getUser().getId();
        long orderId = redisIdWork.nextId("order");
        Long result = stringRedisTemplate.execute(SECKILL_SCRIPT, Collections.emptyList(),
                voucherId.toString(), userId.toString(), String.valueOf(orderId));
        if (result == null) {
            throw new IllegalStateException("秒杀脚本未返回结果");
        }
        if (result != 0) {
            return Result.fail(result == 1 ? "库存不足" : "不能重复下单");
        }
        return Result.ok(orderId);
    }
}
