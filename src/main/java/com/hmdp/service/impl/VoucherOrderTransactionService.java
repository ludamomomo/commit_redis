package com.hmdp.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.service.ISeckillVoucherService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;

@Service
public class VoucherOrderTransactionService {
    @Resource
    private VoucherOrderMapper orderMapper;
    @Resource
    private ISeckillVoucherService seckillVoucherService;

    @Transactional
    public void createOrder(VoucherOrder order) {
        Integer count = orderMapper.selectCount(new QueryWrapper<VoucherOrder>()
                .eq("user_id", order.getUserId()).eq("voucher_id", order.getVoucherId()));
        if (count != null && count > 0) {
            return;
        }
        boolean updated = seckillVoucherService.update()
                .setSql("stock = stock - 1")
                .eq("voucher_id", order.getVoucherId()).gt("stock", 0).update();
        if (!updated) {
            throw new IllegalStateException("数据库库存不足");
        }
        if (orderMapper.insert(order) != 1) {
            throw new IllegalStateException("订单保存失败");
        }
    }
}
