package com.hypo.appstoreprice.common;

import cn.hutool.cache.impl.TimedCache;
import cn.hutool.core.convert.Convert;
import cn.hutool.core.util.NumberUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.http.HttpUtil;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.hypo.appstoreprice.pojo.enums.AreaEnum;
import lombok.experimental.UtilityClass;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * exchange rate util
 *
 * @author hypo
 * @date 2025-09-16
 */
@Slf4j
@UtilityClass
public class ExchangeRateUtil {

    private static final int REQUEST_TIMEOUT_MS = 8_000;

    private static final TimedCache<String, Map<String, BigDecimal>> RATE_CACHE = createRateCache();

    private static TimedCache<String, Map<String, BigDecimal>> createRateCache() {
        TimedCache<String, Map<String, BigDecimal>> cache =
            new TimedCache<>(Duration.ofDays(1L).toMillis(), new ConcurrentHashMap<>());
        cache.schedulePrune(Duration.ofHours(1L).toMillis());
        return cache;
    }

    /**
     * 在并发抓取 Apple 详情前预热人民币汇率，避免在详情抓取线程池中阻塞或误报解析错误。
     */
    public void preloadCnyRates() {
        getExchangeRateMap(AreaEnum.CHINA.getCurrencyCode());
    }

    /**
     * get exchange rate map
     *
     * @param currencyCode currency code
     * @return {@link Map }<{@link String }, {@link BigDecimal }>
     */
    private Map<String, BigDecimal> getExchangeRateMap(String currencyCode) {
        Map<String, BigDecimal> cached = RATE_CACHE.get(currencyCode, false);
        if (Objects.nonNull(cached)) {
            return cached;
        }
        synchronized (ExchangeRateUtil.class) {
            cached = RATE_CACHE.get(currencyCode, false);
            if (Objects.nonNull(cached)) {
                return cached;
            }
            try {
                String body = HttpUtil.get(StrUtil.format("https://open.er-api.com/v6/latest/{}", currencyCode), REQUEST_TIMEOUT_MS);
                JSONObject result = JSON.parseObject(body);
                JSONObject rates = result == null ? null : result.getJSONObject("rates");
                if (Objects.isNull(rates) || rates.isEmpty()) {
                    throw new BizException("汇率数据获取失败，请稍后重试");
                }
                Map<String, BigDecimal> resultMap = new HashMap<>();
                rates.forEach((key, value) -> resultMap.put(key, new BigDecimal(Convert.toStr(value))));
                RATE_CACHE.put(currencyCode, resultMap);
                return resultMap;
            } catch (BizException e) {
                throw e;
            } catch (RuntimeException e) {
                log.warn("get exchange rate failed, currencyCode={}, reason={}", currencyCode, e.toString());
                throw new BizException("汇率数据获取失败，请稍后重试");
            }
        }
    }

    /**
     * convert to cny
     *
     * @param amount       amount
     * @param currencyCode currency code
     * @return {@link BigDecimal }
     */
    public BigDecimal convertToCny(BigDecimal amount, String currencyCode) {
        Map<String, BigDecimal> exchangeRateMap = getExchangeRateMap(AreaEnum.CHINA.getCurrencyCode());
        BigDecimal rate = exchangeRateMap.get(currencyCode);
        if (Objects.isNull(rate)) {
            throw new BizException("未找到币种汇率: {}", currencyCode);
        }
        return NumberUtil.div(amount, rate, 2, RoundingMode.HALF_UP);
    }

}
