package com.hypo.appstoreprice.common;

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
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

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

    private static final String PRIMARY_RATE_URL = "https://open.er-api.com/v6/latest/{}";

    /**
     * 备用汇率源，响应格式与 open.er-api.com 相同；只覆盖欧洲央行约 30 个币种，因此仅在没有可用缓存时使用，且缓存时间较短。
     */
    private static final String FALLBACK_RATE_URL = "https://allratestoday.com/api/compat/exchangerate-api/v6/latest/{}";

    private static final Duration FALLBACK_FRESH_TTL = Duration.ofHours(1L);

    private static final Duration FALLBACK_HARD_TTL = Duration.ofDays(1L);

    private static final Duration RATE_FRESH_TTL = Duration.ofDays(1L);

    private static final Duration RATE_HARD_TTL = Duration.ofDays(7L);

    private static final Duration REFRESH_FAILURE_COOLDOWN = Duration.ofMinutes(5L);

    private static final Duration RATE_PRUNE_INTERVAL = Duration.ofHours(1L);

    private static final int RATE_CACHE_MAX_ENTRIES = 32;

    private static final StaleWhileRevalidateCache<String, Map<String, BigDecimal>> RATE_CACHE = createRateCache();

    private static final Set<String> REFRESHING_CURRENCIES = ConcurrentHashMap.newKeySet();

    private static final ExecutorService REFRESH_EXECUTOR = createRefreshExecutor();

    private static StaleWhileRevalidateCache<String, Map<String, BigDecimal>> createRateCache() {
        StaleWhileRevalidateCache<String, Map<String, BigDecimal>> cache =
            new StaleWhileRevalidateCache<>(RATE_FRESH_TTL, RATE_HARD_TTL, RATE_CACHE_MAX_ENTRIES);
        cache.schedulePrune(RATE_PRUNE_INTERVAL, "exchange-rate-cache-prune");
        return cache;
    }

    private static ExecutorService createRefreshExecutor() {
        return new ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(16),
            runnable -> {
                Thread thread = new Thread(runnable, "exchange-rate-refresh");
                thread.setDaemon(true);
                return thread;
            }
        );
    }

    /**
     * 在并发抓取 Apple 详情前预热人民币汇率，避免在详情抓取线程池中阻塞或误报解析错误。
     * 软过期时直接沿用旧汇率并后台异步刷新。
     */
    public void preloadCnyRates() {
        getExchangeRateMap(AreaEnum.CHINA.getCurrencyCode(), false);
    }

    /**
     * 供后台详情刷新任务调用：若人民币汇率已软过期且不在失败冷却期内，尝试同步刷新一次；
     * 刷新失败时保留并继续使用旧汇率，不中断后台刷新。
     */
    public void refreshCnyRatesIfStaleSync() {
        getExchangeRateMap(AreaEnum.CHINA.getCurrencyCode(), true);
    }

    /**
     * get exchange rate map
     *
     * @param currencyCode         currency code
     * @param syncRefreshWhenStale 软过期时是否同步尝试刷新（失败降级返回旧值）
     * @return {@link Map }<{@link String }, {@link BigDecimal }>
     */
    private Map<String, BigDecimal> getExchangeRateMap(String currencyCode, boolean syncRefreshWhenStale) {
        StaleWhileRevalidateCache.LookupResult<Map<String, BigDecimal>> lookup = RATE_CACHE.get(currencyCode);
        if (lookup.isHit()) {
            if (lookup.refreshEligible()) {
                if (syncRefreshWhenStale) {
                    return refreshStaleRateSync(currencyCode, lookup.value());
                }
                triggerRefreshAsync(currencyCode);
            }
            return lookup.value();
        }
        synchronized (ExchangeRateUtil.class) {
            lookup = RATE_CACHE.get(currencyCode);
            if (lookup.isHit()) {
                if (lookup.refreshEligible() && !syncRefreshWhenStale) {
                    triggerRefreshAsync(currencyCode);
                }
                return lookup.value();
            }
            return loadWithoutCache(currencyCode);
        }
    }

    /**
     * 无可用缓存时加载汇率：主汇率源失败则改用备用源。
     */
    private Map<String, BigDecimal> loadWithoutCache(String currencyCode) {
        try {
            Map<String, BigDecimal> fetched = fetchExchangeRateMap(PRIMARY_RATE_URL, currencyCode);
            RATE_CACHE.put(currencyCode, fetched);
            return fetched;
        } catch (BizException e) {
            Map<String, BigDecimal> fetched = fetchExchangeRateMap(FALLBACK_RATE_URL, currencyCode);
            RATE_CACHE.put(currencyCode, fetched, FALLBACK_FRESH_TTL, FALLBACK_HARD_TTL);
            log.info("exchange rate loaded from fallback source, currencyCode={}", currencyCode);
            return fetched;
        }
    }

    private Map<String, BigDecimal> refreshStaleRateSync(String currencyCode, Map<String, BigDecimal> fallback) {
        synchronized (ExchangeRateUtil.class) {
            StaleWhileRevalidateCache.LookupResult<Map<String, BigDecimal>> lookup = RATE_CACHE.get(currencyCode);
            if (lookup.isHit() && !lookup.refreshEligible()) {
                return lookup.value();
            }
            try {
                Map<String, BigDecimal> fetched = fetchExchangeRateMap(PRIMARY_RATE_URL, currencyCode);
                RATE_CACHE.put(currencyCode, fetched);
                log.info("exchange rate refreshed synchronously, currencyCode={}", currencyCode);
                return fetched;
            } catch (RuntimeException e) {
                RATE_CACHE.markRefreshFailed(currencyCode, REFRESH_FAILURE_COOLDOWN);
                log.warn("sync refresh stale exchange rate failed, fallback to cached rate, currencyCode={}, reason={}",
                    currencyCode, e.toString());
                return lookup.isHit() ? lookup.value() : fallback;
            }
        }
    }

    private void triggerRefreshAsync(String currencyCode) {
        if (!REFRESHING_CURRENCIES.add(currencyCode)) {
            return;
        }
        try {
            REFRESH_EXECUTOR.execute(() -> {
                try {
                    StaleWhileRevalidateCache.LookupResult<Map<String, BigDecimal>> current = RATE_CACHE.get(currencyCode);
                    if (current.isHit() && !current.refreshEligible()) {
                        return;
                    }
                    Map<String, BigDecimal> fetched = fetchExchangeRateMap(PRIMARY_RATE_URL, currencyCode);
                    RATE_CACHE.put(currencyCode, fetched);
                    log.info("exchange rate refreshed asynchronously, currencyCode={}", currencyCode);
                } catch (Throwable t) {
                    RATE_CACHE.markRefreshFailed(currencyCode, REFRESH_FAILURE_COOLDOWN);
                    log.warn("async refresh exchange rate failed, keeping stale cache, currencyCode={}, reason={}",
                        currencyCode, t.toString());
                } finally {
                    REFRESHING_CURRENCIES.remove(currencyCode);
                }
            });
        } catch (RejectedExecutionException e) {
            REFRESHING_CURRENCIES.remove(currencyCode);
            log.warn("skip async exchange rate refresh due to full queue, currencyCode={}", currencyCode);
        }
    }

    private Map<String, BigDecimal> fetchExchangeRateMap(String urlTemplate, String currencyCode) {
        try {
            String body = HttpUtil.get(StrUtil.format(urlTemplate, currencyCode), REQUEST_TIMEOUT_MS);
            JSONObject result = JSON.parseObject(body);
            JSONObject rates = result == null ? null : result.getJSONObject("rates");
            if (Objects.isNull(rates) || rates.isEmpty()) {
                throw new BizException("汇率数据获取失败，请稍后重试");
            }
            Map<String, BigDecimal> resultMap = new HashMap<>();
            rates.forEach((key, value) -> resultMap.put(key, new BigDecimal(Convert.toStr(value))));
            return Map.copyOf(resultMap);
        } catch (BizException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("get exchange rate failed, url={}, currencyCode={}, reason={}", urlTemplate, currencyCode, e.toString());
            throw new BizException("汇率数据获取失败，请稍后重试");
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
        Map<String, BigDecimal> exchangeRateMap = getExchangeRateMap(AreaEnum.CHINA.getCurrencyCode(), false);
        BigDecimal rate = exchangeRateMap.get(currencyCode);
        if (Objects.isNull(rate)) {
            throw new BizException("未找到币种汇率: {}", currencyCode);
        }
        return NumberUtil.div(amount, rate, 2, RoundingMode.HALF_UP);
    }

}
