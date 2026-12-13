package com.hypo.appstoreprice.service;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.ReUtil;
import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.hypo.appstoreprice.common.BizException;
import com.hypo.appstoreprice.common.ExchangeRateUtil;
import com.hypo.appstoreprice.common.StaleWhileRevalidateCache;
import com.hypo.appstoreprice.pojo.bean.Money;
import com.hypo.appstoreprice.pojo.enums.AreaEnum;
import com.hypo.appstoreprice.pojo.request.GetAppListReqDTO;
import com.hypo.appstoreprice.pojo.response.*;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * app service
 *
 * @author hypo
 * @date 2025-09-16
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AppService {

    /**
     * 缓存软过期时长（1 天）：超过后先返回旧值，并在后台异步刷新
     */
    private static final Duration CACHE_FRESH_TTL = Duration.ofDays(1L);

    /**
     * 缓存硬过期时长（7 天）：超过后视为失效并清理，避免长期保留僵尸数据
     */
    private static final Duration CACHE_HARD_TTL = Duration.ofDays(7L);

    /**
     * 空搜索结果的硬缓存时长（5 分钟），避免偶发空结果被长期锁定
     */
    private static final Duration EMPTY_SEARCH_TTL = Duration.ofMinutes(5L);

    /**
     * 后台异步刷新失败后的冷却时长（5 分钟），保留旧值且避免短时间内重复冲击上游
     */
    private static final Duration REFRESH_FAILURE_COOLDOWN = Duration.ofMinutes(5L);

    /**
     * 缓存过期清理周期（30 分钟）
     */
    private static final Duration CACHE_PRUNE_INTERVAL = Duration.ofMinutes(30L);

    /**
     * 搜索缓存最大条目数（按 area:platform:term 计数）
     */
    private static final int SEARCH_CACHE_MAX_ENTRIES = 4_000;

    /**
     * 详情地区缓存最大条目数（按 appId:area 计数）
     */
    private static final int REGION_CACHE_MAX_ENTRIES = 14_000;

    /**
     * 单次搜索 / 详情的总时间预算（45 秒，小于常见 60 秒反向代理超时）
     */
    private static final long TOTAL_BUDGET_MS = 45_000L;

    /**
     * 搜索平台顺序（同时作为去重优先级）
     */
    private static final List<String> SEARCH_PLATFORMS = List.of("iphone", "ipad", "mac", "tv");

    /**
     * 搜索 4 个平台统一的短退避重试间隔（毫秒，共最多重试 8 次）
     */
    private static final long[] SEARCH_RETRY_MS = {300L, 500L, 800L, 1200L, 1500L, 2000L, 2500L, 3000L};

    /**
     * 详情第 2 轮及后续集中补查的轮间等待（毫秒）
     */
    private static final long[] DETAIL_RETRY_ROUND_DELAYS_MS = {800L, 1800L, 3000L};

    /**
     * 详情抓取并发数
     */
    private static final int DETAIL_CONCURRENCY = 3;

    /**
     * 后台异步刷新调度线程数与队列容量
     */
    private static final int REFRESH_CONCURRENCY = 2;

    private static final int REFRESH_QUEUE_CAPACITY = 64;

    /**
     * 按归一化 (areaCode:platform:appName) 细粒度缓存搜索结果（支持 SWR）
     */
    private final StaleWhileRevalidateCache<String, List<GetAppListResDTO>> searchPlatformCache =
        createSwrCache(SEARCH_CACHE_MAX_ENTRIES, "appstore-search-cache-prune");

    /**
     * 按 (appId:areaCode) 细粒度缓存各地区详情（支持 SWR）；Optional.empty() 表示该地区 404 未上架
     */
    private final StaleWhileRevalidateCache<String, Optional<GetAppInfoResDTO>> appRegionCache =
        createSwrCache(REGION_CACHE_MAX_ENTRIES, "appstore-region-cache-prune");

    /**
     * Single-Flight 在途请求表（用完即删，避免锁池泄漏并让同 key 并发共享同一结果）
     */
    private final ConcurrentHashMap<String, CompletableFuture<List<GetAppListResDTO>>> inFlightSearches = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<String, CompletableFuture<List<GetAppInfoResDTO>>> inFlightDetails = new ConcurrentHashMap<>();

    /**
     * 后台异步刷新去重表，防止同一 key 软过期时被并发请求重复触发后台刷新
     */
    private final Set<String> refreshingSearches = ConcurrentHashMap.newKeySet();

    private final Set<String> refreshingDetails = ConcurrentHashMap.newKeySet();

    private final AppStoreHttpClient appStoreHttpClient;

    private final ExecutorService detailExecutor = createDetailExecutor();

    private final ExecutorService refreshExecutor = createRefreshExecutor();

    private static <V> StaleWhileRevalidateCache<String, V> createSwrCache(int maxEntries, String pruneThreadName) {
        StaleWhileRevalidateCache<String, V> cache =
            new StaleWhileRevalidateCache<>(CACHE_FRESH_TTL, CACHE_HARD_TTL, maxEntries);
        cache.schedulePrune(CACHE_PRUNE_INTERVAL, pruneThreadName);
        return cache;
    }

    private static ExecutorService createDetailExecutor() {
        AtomicInteger counter = new AtomicInteger(1);
        return Executors.newFixedThreadPool(DETAIL_CONCURRENCY, runnable -> {
            Thread thread = new Thread(runnable, "appstore-detail-" + counter.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        });
    }

    private static ExecutorService createRefreshExecutor() {
        AtomicInteger counter = new AtomicInteger(1);
        return new ThreadPoolExecutor(
            REFRESH_CONCURRENCY,
            REFRESH_CONCURRENCY,
            0L,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(REFRESH_QUEUE_CAPACITY),
            runnable -> {
                Thread thread = new Thread(runnable, "appstore-cache-refresh-" + counter.getAndIncrement());
                thread.setDaemon(true);
                return thread;
            }
        );
    }

    @PreDestroy
    public void shutdown() {
        searchPlatformCache.cancelPruneSchedule();
        appRegionCache.cancelPruneSchedule();
        refreshExecutor.shutdownNow();
        detailExecutor.shutdown();
    }

    /**
     * get area list
     *
     * @return {@link List }<{@link AreaResDTO }>
     */
    public List<AreaResDTO> getAreaList() {
        return Arrays.stream(AreaEnum.values()).map(item -> {
            AreaResDTO resDTO = new AreaResDTO();
            resDTO.setCode(item.getCode());
            resDTO.setName(item.getName());
            return resDTO;
        }).collect(Collectors.toList());
    }

    /**
     * get app list
     *
     * @param reqDTO req dto
     * @return {@link List }<{@link GetAppListResDTO }>
     */
    public List<GetAppListResDTO> getAppList(GetAppListReqDTO reqDTO) {
        String areaCode = StrUtil.trim(reqDTO.getAreaCode()).toLowerCase(Locale.ROOT);
        String appName = StrUtil.trim(reqDTO.getAppName());

        CachedSearchSnapshot cached = inspectCachedSearch(areaCode, appName);
        if (cached != null) {
            if (cached.needsRefresh()) {
                triggerSearchRefreshAsync(areaCode, appName);
            }
            return cached.results();
        }

        String flightKey = searchFlightKey(areaCode, appName);
        return executeSingleFlight(inFlightSearches, flightKey, () -> doGetAppList(areaCode, appName));
    }

    private List<GetAppListResDTO> doGetAppList(String areaCode, String appName) {
        CachedSearchSnapshot cached = inspectCachedSearch(areaCode, appName);
        if (cached != null) {
            if (cached.needsRefresh()) {
                triggerSearchRefreshAsync(areaCode, appName);
            }
            return cached.results();
        }

        long startNanos = System.nanoTime();
        long deadlineNanos = startNanos + Duration.ofMillis(TOTAL_BUDGET_MS).toNanos();
        String encodedTerm = URLEncoder.encode(appName, StandardCharsets.UTF_8).replace("+", "%20");
        List<GetAppListResDTO> resultList = new ArrayList<>();
        int totalAttempts = 0;
        boolean needsAsyncRefresh = false;

        for (String platform : SEARCH_PLATFORMS) {
            String platformKey = searchCacheKey(areaCode, platform, appName);
            StaleWhileRevalidateCache.LookupResult<List<GetAppListResDTO>> cachedPlatform =
                searchPlatformCache.get(platformKey);
            if (cachedPlatform.isHit()) {
                resultList.addAll(cachedPlatform.value());
                if (cachedPlatform.refreshEligible()) {
                    needsAsyncRefresh = true;
                }
                continue;
            }

            String searchUrl = StrUtil.format("https://apps.apple.com/{}/{}/search?term={}", areaCode, platform, encodedTerm);
            AppStoreHttpClient.ParsedFetchResult<List<GetAppListResDTO>> fetched =
                appStoreHttpClient.fetchAndParseWithRetry(
                    AppStoreHttpClient.Endpoint.SEARCH,
                    searchUrl,
                    false,
                    SEARCH_RETRY_MS,
                    deadlineNanos,
                    body -> parseSearchResults(body, platform, areaCode, appName)
                );
            totalAttempts += fetched.attempts();

            if (fetched.status() != AppStoreHttpClient.FetchStatus.OK) {
                long elapsedMs = elapsedMillis(startNanos);
                log.warn("search summary: area={}, term={}, outcome=FAILED({}), failedPlatform={}, elapsedMs={}, totalAttempts={}",
                    areaCode, appName, fetched.status(), platform, elapsedMs, totalAttempts);
                throw buildFailureException("搜索失败", fetched.status(), fetched.httpStatus(), fetched.detail());
            }

            List<GetAppListResDTO> platformResults = fetched.value();
            putSearchPlatformCache(platformKey, platformResults);
            resultList.addAll(platformResults);
        }

        if (needsAsyncRefresh) {
            triggerSearchRefreshAsync(areaCode, appName);
        }

        List<GetAppListResDTO> merged = mergeAndSortSearchResults(resultList, appName);
        log.info("search summary: area={}, term={}, outcome=OK, elapsedMs={}, totalAttempts={}, resultCount={}",
            areaCode, appName, elapsedMillis(startNanos), totalAttempts, merged.size());
        return merged;
    }

    /**
     * get app info
     *
     * @param appId app id
     * @return {@link List }<{@link GetAppInfoResDTO }>
     */
    public List<GetAppInfoResDTO> getAppInfo(String appId) {
        String cleanAppId = StrUtil.trim(appId);
        CachedAppInfoSnapshot cached = inspectCachedAppInfo(cleanAppId);
        if (cached != null) {
            if (cached.needsRefresh()) {
                triggerDetailRefreshAsync(cleanAppId);
            }
            return cached.results();
        }
        return executeSingleFlight(inFlightDetails, cleanAppId, () -> doGetAppInfo(cleanAppId));
    }

    private List<GetAppInfoResDTO> doGetAppInfo(String appId) {
        CachedAppInfoSnapshot cached = inspectCachedAppInfo(appId);
        if (cached != null) {
            if (cached.needsRefresh()) {
                triggerDetailRefreshAsync(appId);
            }
            return cached.results();
        }

        // 先预热汇率，避免在 3 线程详情池内阻塞或将汇率失败误报为页面解析错误
        ExchangeRateUtil.preloadCnyRates();

        long startNanos = System.nanoTime();
        long deadlineNanos = startNanos + Duration.ofMillis(TOTAL_BUDGET_MS).toNanos();
        List<AreaEnum> missingAreas = new ArrayList<>();
        boolean hasStaleRegions = false;
        for (AreaEnum area : AreaEnum.values()) {
            StaleWhileRevalidateCache.LookupResult<Optional<GetAppInfoResDTO>> lookup =
                appRegionCache.get(regionCacheKey(appId, area));
            if (!lookup.isHit()) {
                missingAreas.add(area);
            } else if (lookup.refreshEligible()) {
                hasStaleRegions = true;
            }
        }

        int retryRounds = 0;
        BatchFetchOutcome outcome = fetchAreasBatch(appId, missingAreas, deadlineNanos);
        List<AreaEnum> retryAreas = outcome.retryableAreas();
        FailureInfo lastFailure = outcome.lastFailure();

        if (outcome.nonRetryableFailure() != null) {
            logDetailFailure(appId, startNanos, missingAreas.size(), retryRounds, outcome.nonRetryableFailure());
            throw buildFailureException("查询应用详情失败", outcome.nonRetryableFailure());
        }

        for (int round = 0; round < DETAIL_RETRY_ROUND_DELAYS_MS.length && !retryAreas.isEmpty(); round++) {
            long delayMs = appStoreHttpClient.applyJitter(DETAIL_RETRY_ROUND_DELAYS_MS[round]);
            if (appStoreHttpClient.remainingMillis(deadlineNanos) - delayMs < 1_000L) {
                FailureInfo timeoutFailure = new FailureInfo(AppStoreHttpClient.FetchStatus.TIMEOUT, -1, "查询超时");
                logDetailFailure(appId, startNanos, missingAreas.size(), retryRounds, timeoutFailure);
                throw buildFailureException("查询应用详情失败", timeoutFailure);
            }
            retryRounds++;
            log.warn("appId={} has {} areas to retry in round #{}, wait {}ms: {}",
                appId, retryAreas.size(), retryRounds, delayMs,
                retryAreas.stream().map(AreaEnum::getCode).toList());
            if (!appStoreHttpClient.sleepQuietly(delayMs)) {
                throw new BizException("查询应用详情已中断，请稍后重试");
            }
            BatchFetchOutcome retryOutcome = fetchAreasBatch(appId, retryAreas, deadlineNanos);
            retryAreas = retryOutcome.retryableAreas();
            if (retryOutcome.lastFailure() != null) {
                lastFailure = retryOutcome.lastFailure();
            }
            if (retryOutcome.nonRetryableFailure() != null) {
                logDetailFailure(appId, startNanos, missingAreas.size(), retryRounds, retryOutcome.nonRetryableFailure());
                throw buildFailureException("查询应用详情失败", retryOutcome.nonRetryableFailure());
            }
        }

        List<GetAppInfoResDTO> resultList = new ArrayList<>();
        List<String> failedAreas = new ArrayList<>();
        for (AreaEnum area : AreaEnum.values()) {
            StaleWhileRevalidateCache.LookupResult<Optional<GetAppInfoResDTO>> lookup =
                appRegionCache.get(regionCacheKey(appId, area));
            if (!lookup.isHit()) {
                failedAreas.add(area.getCode());
            } else {
                lookup.value().ifPresent(resultList::add);
                if (lookup.refreshEligible()) {
                    hasStaleRegions = true;
                }
            }
        }

        if (!failedAreas.isEmpty()) {
            log.error("appId={} incomplete regions, failedAreas={}", appId, failedAreas);
            FailureInfo failure = lastFailure != null
                ? lastFailure
                : new FailureInfo(AppStoreHttpClient.FetchStatus.IO_ERROR, -1, "部分地区未获取成功");
            logDetailFailure(appId, startNanos, missingAreas.size(), retryRounds, failure);
            throw buildFailureException("查询应用详情失败", failure);
        }

        if (hasStaleRegions) {
            triggerDetailRefreshAsync(appId);
        }

        List<GetAppInfoResDTO> sorted = sortAppInfoList(resultList);
        log.info("detail summary: appId={}, outcome=OK, elapsedMs={}, fetchedRegions={}, retryRounds={}, resultCount={}",
            appId, elapsedMillis(startNanos), missingAreas.size(), retryRounds, sorted.size());
        return sorted;
    }

    private void triggerSearchRefreshAsync(String areaCode, String appName) {
        String flightKey = searchFlightKey(areaCode, appName);
        if (inFlightSearches.containsKey(flightKey) || !refreshingSearches.add(flightKey)) {
            return;
        }
        try {
            refreshExecutor.execute(() -> {
                try {
                    refreshSearchInBackground(areaCode, appName);
                } finally {
                    refreshingSearches.remove(flightKey);
                }
            });
        } catch (RejectedExecutionException e) {
            refreshingSearches.remove(flightKey);
            log.warn("skip async search refresh due to full queue: area={}, term={}", areaCode, appName);
        }
    }

    private void refreshSearchInBackground(String areaCode, String appName) {
        List<String> targetPlatforms = new ArrayList<>();
        for (String platform : SEARCH_PLATFORMS) {
            String platformKey = searchCacheKey(areaCode, platform, appName);
            StaleWhileRevalidateCache.LookupResult<List<GetAppListResDTO>> lookup =
                searchPlatformCache.get(platformKey);
            if (!lookup.isHit() || lookup.refreshEligible()) {
                targetPlatforms.add(platform);
            }
        }
        if (targetPlatforms.isEmpty()) {
            return;
        }

        long startNanos = System.nanoTime();
        long deadlineNanos = startNanos + Duration.ofMillis(TOTAL_BUDGET_MS).toNanos();
        String encodedTerm = URLEncoder.encode(appName, StandardCharsets.UTF_8).replace("+", "%20");
        int totalAttempts = 0;
        int refreshedPlatforms = 0;

        for (int i = 0; i < targetPlatforms.size(); i++) {
            String platform = targetPlatforms.get(i);
            String platformKey = searchCacheKey(areaCode, platform, appName);
            try {
                String searchUrl = StrUtil.format("https://apps.apple.com/{}/{}/search?term={}", areaCode, platform, encodedTerm);
                AppStoreHttpClient.ParsedFetchResult<List<GetAppListResDTO>> fetched =
                    appStoreHttpClient.fetchAndParseWithRetry(
                        AppStoreHttpClient.Endpoint.SEARCH,
                        searchUrl,
                        false,
                        SEARCH_RETRY_MS,
                        deadlineNanos,
                        body -> parseSearchResults(body, platform, areaCode, appName)
                    );
                totalAttempts += fetched.attempts();
                if (fetched.status() != AppStoreHttpClient.FetchStatus.OK) {
                    markRemainingSearchPlatformsFailed(areaCode, appName, targetPlatforms, i);
                    log.warn("search refresh summary: area={}, term={}, outcome=FAILED({}), failedPlatform={}, refreshedPlatforms={}, elapsedMs={}, totalAttempts={}",
                        areaCode, appName, fetched.status(), platform, refreshedPlatforms, elapsedMillis(startNanos), totalAttempts);
                    return;
                }
                putSearchPlatformCache(platformKey, fetched.value());
                refreshedPlatforms++;
            } catch (Throwable t) {
                markRemainingSearchPlatformsFailed(areaCode, appName, targetPlatforms, i);
                log.warn("search refresh summary: area={}, term={}, outcome=ERROR, failedPlatform={}, refreshedPlatforms={}, elapsedMs={}, reason={}",
                    areaCode, appName, platform, refreshedPlatforms, elapsedMillis(startNanos), t.toString());
                return;
            }
        }

        log.info("search refresh summary: area={}, term={}, outcome=OK, elapsedMs={}, refreshedPlatforms={}, totalAttempts={}",
            areaCode, appName, elapsedMillis(startNanos), refreshedPlatforms, totalAttempts);
    }

    private void markRemainingSearchPlatformsFailed(
        String areaCode,
        String appName,
        List<String> targetPlatforms,
        int fromIndex
    ) {
        for (int j = fromIndex; j < targetPlatforms.size(); j++) {
            searchPlatformCache.markRefreshFailed(
                searchCacheKey(areaCode, targetPlatforms.get(j), appName),
                REFRESH_FAILURE_COOLDOWN
            );
        }
    }

    private void triggerDetailRefreshAsync(String appId) {
        if (inFlightDetails.containsKey(appId) || !refreshingDetails.add(appId)) {
            return;
        }
        try {
            refreshExecutor.execute(() -> {
                try {
                    refreshAppInfoInBackground(appId);
                } finally {
                    refreshingDetails.remove(appId);
                }
            });
        } catch (RejectedExecutionException e) {
            refreshingDetails.remove(appId);
            log.warn("skip async detail refresh due to full queue: appId={}", appId);
        }
    }

    private void refreshAppInfoInBackground(String appId) {
        List<AreaEnum> targetAreas = new ArrayList<>();
        for (AreaEnum area : AreaEnum.values()) {
            StaleWhileRevalidateCache.LookupResult<Optional<GetAppInfoResDTO>> lookup =
                appRegionCache.get(regionCacheKey(appId, area));
            if (!lookup.isHit() || lookup.refreshEligible()) {
                targetAreas.add(area);
            }
        }
        if (targetAreas.isEmpty()) {
            return;
        }

        long startNanos = System.nanoTime();
        long deadlineNanos = startNanos + Duration.ofMillis(TOTAL_BUDGET_MS).toNanos();
        Set<AreaEnum> succeededAreas = EnumSet.noneOf(AreaEnum.class);
        int retryRounds = 0;

        try {
            // 后台任务不阻塞用户，若汇率同步软过期则先尝试刷新一次（失败沿用旧汇率）
            ExchangeRateUtil.refreshCnyRatesIfStaleSync();

            BatchFetchOutcome outcome = fetchAreasBatch(appId, targetAreas, deadlineNanos);
            succeededAreas.addAll(outcome.succeededAreas());
            List<AreaEnum> retryAreas = outcome.retryableAreas();
            FailureInfo lastFailure = outcome.nonRetryableFailure() != null
                ? outcome.nonRetryableFailure()
                : outcome.lastFailure();

            if (outcome.nonRetryableFailure() == null) {
                for (int round = 0; round < DETAIL_RETRY_ROUND_DELAYS_MS.length && !retryAreas.isEmpty(); round++) {
                    long delayMs = appStoreHttpClient.applyJitter(DETAIL_RETRY_ROUND_DELAYS_MS[round]);
                    if (appStoreHttpClient.remainingMillis(deadlineNanos) - delayMs < 1_000L) {
                        lastFailure = new FailureInfo(AppStoreHttpClient.FetchStatus.TIMEOUT, -1, "后台刷新超时");
                        break;
                    }
                    retryRounds++;
                    if (!appStoreHttpClient.sleepQuietly(delayMs)) {
                        lastFailure = new FailureInfo(AppStoreHttpClient.FetchStatus.IO_ERROR, -1, "后台刷新被中断");
                        break;
                    }
                    BatchFetchOutcome retryOutcome = fetchAreasBatch(appId, retryAreas, deadlineNanos);
                    succeededAreas.addAll(retryOutcome.succeededAreas());
                    retryAreas = retryOutcome.retryableAreas();
                    if (retryOutcome.lastFailure() != null) {
                        lastFailure = retryOutcome.lastFailure();
                    }
                    if (retryOutcome.nonRetryableFailure() != null) {
                        lastFailure = retryOutcome.nonRetryableFailure();
                        break;
                    }
                }
            }

            List<String> failedAreaCodes = markUnrefreshedAreasFailed(appId, targetAreas, succeededAreas);
            if (failedAreaCodes.isEmpty()) {
                log.info("detail refresh summary: appId={}, outcome=OK, elapsedMs={}, targetRegions={}, refreshedRegions={}, retryRounds={}",
                    appId, elapsedMillis(startNanos), targetAreas.size(), succeededAreas.size(), retryRounds);
            } else {
                String statusText = lastFailure != null ? lastFailure.status().name() : "INCOMPLETE";
                log.warn("detail refresh summary: appId={}, outcome=PARTIAL({}), elapsedMs={}, targetRegions={}, refreshedRegions={}, failedRegions={}, retryRounds={}",
                    appId, statusText, elapsedMillis(startNanos), targetAreas.size(), succeededAreas.size(), failedAreaCodes, retryRounds);
            }
        } catch (Throwable t) {
            List<String> failedAreaCodes = markUnrefreshedAreasFailed(appId, targetAreas, succeededAreas);
            log.warn("detail refresh summary: appId={}, outcome=ERROR, elapsedMs={}, targetRegions={}, refreshedRegions={}, failedRegions={}, reason={}",
                appId, elapsedMillis(startNanos), targetAreas.size(), succeededAreas.size(), failedAreaCodes, t.toString());
        }
    }

    private List<String> markUnrefreshedAreasFailed(
        String appId,
        List<AreaEnum> targetAreas,
        Set<AreaEnum> succeededAreas
    ) {
        List<String> failedAreaCodes = new ArrayList<>();
        for (AreaEnum area : targetAreas) {
            if (!succeededAreas.contains(area)) {
                appRegionCache.markRefreshFailed(regionCacheKey(appId, area), REFRESH_FAILURE_COOLDOWN);
                failedAreaCodes.add(area.getCode());
            }
        }
        return failedAreaCodes;
    }

    private void putSearchPlatformCache(String platformKey, List<GetAppListResDTO> platformResults) {
        if (platformResults.isEmpty()) {
            searchPlatformCache.put(platformKey, platformResults, EMPTY_SEARCH_TTL, EMPTY_SEARCH_TTL);
        } else {
            searchPlatformCache.put(platformKey, platformResults);
        }
    }

    /**
     * get app info comparison
     *
     * @param appId app id
     * @return {@link List }<{@link GetAppInfoComparisonResDTO }>
     */
    public List<GetAppInfoComparisonResDTO> getAppInfoComparison(String appId) {
        List<GetAppInfoResDTO> appInfoList = this.getAppInfo(appId);
        if (CollUtil.isEmpty(appInfoList)) {
            return new ArrayList<>();
        }

        // 用于存储比较结果，key 为购买项目名称
        Map<String, List<Money>> comparisonMap = new LinkedHashMap<>();

        // 收集各地区的 App 本体价格
        List<Money> appPriceList = appInfoList.stream()
            .map(GetAppInfoResDTO::getPrice)
            .collect(Collectors.toList());
        // 仅在至少一个地区收费时返回软件本体，并保留所有地区价格供比较。
        if (appPriceList.stream().anyMatch(price -> price.getPrice().signum() > 0)) {
            comparisonMap.put("软件本体", appPriceList);
        }

        // 收集各地区的内购价格，按内购项目名称分组
        // 同一地区可能存在相同名称的内购项目，先按价格升序排序后再编序号区分
        for (GetAppInfoResDTO appInfo : appInfoList) {
            if (CollUtil.isEmpty(appInfo.getInAppPurchaseList())) {
                continue;
            }
            // 先按价格升序排序
            List<InAppPurchaseDTO> sortedPurchaseList = appInfo.getInAppPurchaseList().stream()
                .sorted(Comparator.comparing(item -> item.getPrice().getCnyPrice()))
                .toList();
            // 记录当前地区每个内购项目名称出现的次数
            Map<String, Integer> objectCountMap = new HashMap<>();
            for (InAppPurchaseDTO purchase : sortedPurchaseList) {
                String objectName = purchase.getObject();
                int count = objectCountMap.getOrDefault(objectName, 0) + 1;
                objectCountMap.put(objectName, count);
                // 如果同名项目出现多次，使用 "名称 #序号" 的格式区分
                String key = count > 1 ? StrUtil.format("{} #{}", objectName, count) : objectName;
                comparisonMap.computeIfAbsent(key, k -> new ArrayList<>()).add(purchase.getPrice());
            }
        }

        // 对每个内购项目的价格列表按人民币价格升序排序，并构建结果
        // 最终按价格列表数量降序排序（更多地区有售的项目排在前面）
        return comparisonMap.entrySet().stream()
            .map(entry -> {
                GetAppInfoComparisonResDTO resDTO = new GetAppInfoComparisonResDTO();
                resDTO.setObject(entry.getKey());
                resDTO.setPriceList(entry.getValue().stream()
                    .sorted(Comparator.comparing(Money::getCnyPrice))
                    .collect(Collectors.toList()));
                return resDTO;
            })
            .sorted(Comparator.comparing((GetAppInfoComparisonResDTO item) -> item.getPriceList().size()).reversed())
            .collect(Collectors.toList());
    }

    private <T> T executeSingleFlight(
        ConcurrentHashMap<String, CompletableFuture<T>> inFlightMap,
        String key,
        Supplier<T> supplier
    ) {
        CompletableFuture<T> created = new CompletableFuture<>();
        CompletableFuture<T> existing = inFlightMap.putIfAbsent(key, created);
        if (existing != null) {
            return awaitSingleFlight(existing);
        }
        try {
            T result = supplier.get();
            created.complete(result);
            return result;
        } catch (Throwable t) {
            created.completeExceptionally(t);
            if (t instanceof RuntimeException re) {
                throw re;
            }
            throw new BizException("查询失败，请稍后重试");
        } finally {
            inFlightMap.remove(key, created);
        }
    }

    private <T> T awaitSingleFlight(CompletableFuture<T> future) {
        try {
            return future.get(TOTAL_BUDGET_MS + 5_000L, TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new BizException("查询失败，请稍后重试");
        } catch (TimeoutException e) {
            throw new BizException("查询超时，请稍后重试");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BizException("查询已中断，请稍后重试");
        }
    }

    private record CachedSearchSnapshot(List<GetAppListResDTO> results, boolean needsRefresh) {
    }

    private record CachedAppInfoSnapshot(List<GetAppInfoResDTO> results, boolean needsRefresh) {
    }

    private record FailureInfo(AppStoreHttpClient.FetchStatus status, int httpStatus, String detail) {
    }

    private record AreaFetchAttempt(AreaEnum area, FailureInfo failure, boolean retryable) {
    }

    private record BatchFetchOutcome(
        List<AreaEnum> succeededAreas,
        List<AreaEnum> retryableAreas,
        FailureInfo lastFailure,
        FailureInfo nonRetryableFailure
    ) {
    }

    private BatchFetchOutcome fetchAreasBatch(String appId, List<AreaEnum> areas, long deadlineNanos) {
        List<CompletableFuture<AreaFetchAttempt>> futures = areas.stream()
            .map(area -> CompletableFuture.supplyAsync(() -> fetchSingleArea(appId, area, deadlineNanos), detailExecutor))
            .toList();

        List<AreaEnum> succeededAreas = new ArrayList<>();
        List<AreaEnum> retryableAreas = new ArrayList<>();
        FailureInfo lastFailure = null;
        FailureInfo nonRetryableFailure = null;

        for (int i = 0; i < futures.size(); i++) {
            CompletableFuture<AreaFetchAttempt> future = futures.get(i);
            long remainingMs = Math.max(1L, appStoreHttpClient.remainingMillis(deadlineNanos));
            try {
                AreaFetchAttempt attempt = future.get(remainingMs, TimeUnit.MILLISECONDS);
                if (attempt.failure() == null) {
                    succeededAreas.add(attempt.area());
                } else if (attempt.retryable()) {
                    retryableAreas.add(attempt.area());
                } else if (nonRetryableFailure == null) {
                    nonRetryableFailure = attempt.failure();
                }
                if (attempt.failure() != null) {
                    lastFailure = attempt.failure();
                }
            } catch (TimeoutException e) {
                for (int j = i; j < futures.size(); j++) {
                    futures.get(j).cancel(true);
                }
                FailureInfo timeout = new FailureInfo(AppStoreHttpClient.FetchStatus.TIMEOUT, -1, "查询超时");
                return new BatchFetchOutcome(succeededAreas, List.of(), timeout, timeout);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                for (int j = i; j < futures.size(); j++) {
                    futures.get(j).cancel(true);
                }
                FailureInfo interrupted = new FailureInfo(AppStoreHttpClient.FetchStatus.IO_ERROR, -1, "请求被中断");
                return new BatchFetchOutcome(succeededAreas, List.of(), interrupted, interrupted);
            } catch (ExecutionException e) {
                if (e.getCause() instanceof BizException biz) {
                    throw biz;
                }
                FailureInfo err = new FailureInfo(AppStoreHttpClient.FetchStatus.IO_ERROR, -1, "地区详情查询异常");
                lastFailure = err;
                retryableAreas.add(areas.get(i));
            }
        }
        return new BatchFetchOutcome(succeededAreas, retryableAreas, lastFailure, nonRetryableFailure);
    }

    private AreaFetchAttempt fetchSingleArea(String appId, AreaEnum areaEnum, long deadlineNanos) {
        String appStoreUrl = StrUtil.format("https://apps.apple.com/{}/app/id{}", areaEnum.getCode(), appId);
        AppStoreHttpClient.ParsedFetchResult<GetAppInfoResDTO> fetched =
            appStoreHttpClient.fetchAndParseOnce(
                AppStoreHttpClient.Endpoint.DETAIL,
                appStoreUrl,
                true,
                deadlineNanos,
                body -> parseAppInfo(body, appId, areaEnum, appStoreUrl)
            );
        String key = regionCacheKey(appId, areaEnum);

        if (fetched.status() == AppStoreHttpClient.FetchStatus.NOT_FOUND) {
            log.info("{}-{}:not_found (404)", appId, areaEnum.getCode());
            appRegionCache.put(key, Optional.empty());
            return new AreaFetchAttempt(areaEnum, null, false);
        }

        if (fetched.status() == AppStoreHttpClient.FetchStatus.OK) {
            log.info("{}-{}:success", appId, areaEnum.getCode());
            appRegionCache.put(key, Optional.of(fetched.value()));
            return new AreaFetchAttempt(areaEnum, null, false);
        }

        log.warn("{}-{}:failed, status={}, http={}, detail={}",
            appId, areaEnum.getCode(), fetched.status(), fetched.httpStatus(), fetched.detail());
        FailureInfo failure = new FailureInfo(fetched.status(), fetched.httpStatus(), fetched.detail());
        return new AreaFetchAttempt(areaEnum, failure, fetched.isRetryable());
    }

    private CachedSearchSnapshot inspectCachedSearch(String areaCode, String appName) {
        List<GetAppListResDTO> resultList = new ArrayList<>();
        boolean needsRefresh = false;
        for (String platform : SEARCH_PLATFORMS) {
            StaleWhileRevalidateCache.LookupResult<List<GetAppListResDTO>> cached =
                searchPlatformCache.get(searchCacheKey(areaCode, platform, appName));
            if (!cached.isHit()) {
                return null;
            }
            if (cached.refreshEligible()) {
                needsRefresh = true;
            }
            resultList.addAll(cached.value());
        }
        return new CachedSearchSnapshot(mergeAndSortSearchResults(resultList, appName), needsRefresh);
    }

    private CachedAppInfoSnapshot inspectCachedAppInfo(String appId) {
        List<GetAppInfoResDTO> resultList = new ArrayList<>();
        boolean needsRefresh = false;
        for (AreaEnum area : AreaEnum.values()) {
            StaleWhileRevalidateCache.LookupResult<Optional<GetAppInfoResDTO>> cached =
                appRegionCache.get(regionCacheKey(appId, area));
            if (!cached.isHit()) {
                return null;
            }
            if (cached.refreshEligible()) {
                needsRefresh = true;
            }
            cached.value().ifPresent(resultList::add);
        }
        return new CachedAppInfoSnapshot(sortAppInfoList(resultList), needsRefresh);
    }

    private List<GetAppListResDTO> parseSearchResults(String html, String platform, String areaCode, String appName) {
        Document doc = Jsoup.parse(html);
        Element scriptElement = doc.selectFirst("#serialized-server-data");
        if (Objects.isNull(scriptElement)) {
            log.error("scriptElement is null, areaCode={}, platform={}, appName={}", areaCode, platform, appName);
            return null;
        }
        try {
            JSONObject pageData = extractPageData(scriptElement);
            if (pageData == null) {
                return null;
            }
            JSONArray shelves = pageData.getJSONArray("shelves");
            if (CollUtil.isEmpty(shelves)) {
                return List.of();
            }
            JSONArray items = shelves.getJSONObject(0).getJSONArray("items");
            if (CollUtil.isEmpty(items)) {
                return List.of();
            }
            JSONArray data = new JSONArray();
            for (int i = 0; i < items.size(); i++) {
                JSONObject item = items.getJSONObject(i);
                JSONObject lockup = item.getJSONObject("lockup");
                if (Objects.nonNull(lockup) && !"bundle".equals(item.getString("resultType"))) {
                    data.add(lockup);
                }
            }
            List<AppStoreSearchResultDTO> entitySearchResultList = data.toList(AppStoreSearchResultDTO.class);
            return entitySearchResultList.stream().map(item -> {
                GetAppListResDTO dto = new GetAppListResDTO();
                dto.setAppId(item.getAdamId());
                dto.setAppName(item.getTitle());
                dto.setAppImage(item.getIcon() == null ? null : item.getIcon().getTemplate());
                dto.setAppDesc(item.getSubtitle());
                dto.setPlatform(platform);
                return dto;
            }).toList();
        } catch (RuntimeException e) {
            log.error("parse search html failed, areaCode={}, platform={}, appName={}", areaCode, platform, appName, e);
            return null;
        }
    }

    private GetAppInfoResDTO parseAppInfo(String html, String appId, AreaEnum areaEnum, String appStoreUrl) {
        Document doc = Jsoup.parse(html);
        Element scriptElement = doc.selectFirst("#serialized-server-data");
        if (Objects.isNull(scriptElement)) {
            log.error("appId={}, area={}, script element not found", appId, areaEnum.getCode());
            return null;
        }
        try {
            JSONObject jsonResult = extractPageData(scriptElement);
            if (jsonResult == null
                || jsonResult.getJSONObject("lockup") == null
                || jsonResult.getJSONObject("shelfMapping") == null) {
                log.error("appId={}, area={}, missing app detail fields in page data", appId, areaEnum.getCode());
                return null;
            }
            GetAppInfoResDTO resDTO = new GetAppInfoResDTO();
            resDTO.setAppId(appId);
            resDTO.setArea(areaEnum.getCode());
            resDTO.setAreaName(areaEnum.getName());
            // 提取应用名称
            resDTO.setName(jsonResult.getString("title"));
            // 提取副标题
            resDTO.setSubtitle(jsonResult.getJSONObject("lockup").getString("subtitle"));
            // 提取开发者信息
            JSONObject developerAction = jsonResult.getJSONObject("developerAction");
            resDTO.setDeveloper(developerAction == null ? null : developerAction.getString("title"));
            resDTO.setAppStoreUrl(appStoreUrl);
            // 提取价格信息
            JSONObject offerDisplay = jsonResult.getJSONObject("lockup").getJSONObject("offerDisplayProperties");
            resDTO.setPrice(parsePrice(offerDisplay == null ? null : offerDisplay.getString("priceFormatted"), areaEnum));
            // 查找所有内购列表项
            JSONObject information = jsonResult.getJSONObject("shelfMapping").getJSONObject("information");
            JSONArray infoItems = information == null ? null : information.getJSONArray("items");
            JSONArray inAppPurchaseArray = infoItems == null ? new JSONArray() : infoItems
                .toList(JSONObject.class)
                .stream()
                .filter(item -> areaEnum.getInAppPurchaseStr().equals(item.getString("title")))
                .findFirst()
                .map(item -> item.getJSONArray("items"))
                .orElse(new JSONArray());
            // 存储解析结果
            List<InAppPurchaseDTO> inAppPurchaseList = new ArrayList<>();
            for (int i = 0; i < inAppPurchaseArray.size(); i++) {
                JSONObject purchaseItem = inAppPurchaseArray.getJSONObject(i);
                if (!"textPair".equals(purchaseItem.getString("$kind"))) {
                    continue;
                }
                String object = purchaseItem.getString("leadingText");
                String price = purchaseItem.getString("trailingText");
                if (StrUtil.isBlank(object) || StrUtil.isBlank(price)) {
                    log.warn("invalid in-app purchase data, appId={}, area={}", appId, areaEnum.getCode());
                    continue;
                }
                InAppPurchaseDTO purchaseDTO = new InAppPurchaseDTO();
                purchaseDTO.setObject(object);
                purchaseDTO.setPrice(parsePrice(price, areaEnum));
                inAppPurchaseList.add(purchaseDTO);
            }
            resDTO.setInAppPurchaseList(inAppPurchaseList);
            return resDTO;
        } catch (BizException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("parse app detail failed, appId={}, area={}", appId, areaEnum.getCode(), e);
            return null;
        }
    }

    private JSONObject extractPageData(Element scriptElement) {
        String raw = StrUtil.trim(scriptElement.data());
        if (StrUtil.isBlank(raw)) {
            raw = StrUtil.trim(scriptElement.html());
        }
        JSONObject root = JSON.parseObject(raw);
        if (root == null) {
            return null;
        }
        JSONArray dataArray = root.getJSONArray("data");
        if (CollUtil.isEmpty(dataArray)) {
            return null;
        }
        return dataArray.getJSONObject(0).getJSONObject("data");
    }

    private List<GetAppListResDTO> mergeAndSortSearchResults(List<GetAppListResDTO> resultList, String appName) {
        // 按固定平台优先级去重，避免请求顺序影响应用图标和平台。
        return resultList.stream()
            .sorted(Comparator.comparingInt(item -> SEARCH_PLATFORMS.indexOf(item.getPlatform())))
            .collect(Collectors.toMap(
                GetAppListResDTO::getAppId,
                Function.identity(),
                (existingValue, newValue) -> existingValue,
                LinkedHashMap::new))
            .values()
            .stream()
            .sorted(Comparator.comparingInt(item -> {
                if (StrUtil.equalsIgnoreCase(item.getAppName(), appName)) {
                    return 0;
                }
                if (StrUtil.startWithAnyIgnoreCase(item.getAppName(), appName)) {
                    return 1;
                }
                if (StrUtil.containsAll(item.getAppName().toLowerCase(Locale.ROOT), appName.toLowerCase(Locale.ROOT).split(StrUtil.EMPTY))) {
                    return 2;
                }
                return 3;
            }))
            .toList();
    }

    private List<GetAppInfoResDTO> sortAppInfoList(List<GetAppInfoResDTO> resultList) {
        // 有售价的应用按价格升序，有内购的应用按最低内购价格升序
        return resultList.stream()
            .sorted(Comparator.comparing(item -> item.getPrice().getCnyPrice()))
            .sorted(Comparator.comparing(
                item -> item.getInAppPurchaseList().stream()
                    .min(Comparator.comparing(ele -> ele.getPrice().getCnyPrice()))
                    .orElse(InAppPurchaseDTO.none())
                    .getPrice().getCnyPrice()))
            .collect(Collectors.toList());
    }

    /**
     * parse price
     *
     * @param priceStr price str
     * @param areaEnum area enum
     * @return {@link Money }
     */
    private Money parsePrice(String priceStr, AreaEnum areaEnum) {
        if (StrUtil.isBlank(priceStr)) {
            return new Money(areaEnum.getCurrencyCode(), BigDecimal.ZERO);
        }
        priceStr = priceStr.replace(areaEnum.getThousandsSeparator(), StrUtil.EMPTY);
        if (StrUtil.DOT.equals(areaEnum.getThousandsSeparator())) {
            priceStr = priceStr.replace(StrUtil.COMMA, StrUtil.DOT);
        }
        priceStr = ReUtil.get("\\d+(\\.\\d+)?", priceStr, 0);
        if (StrUtil.isBlank(priceStr)) {
            return new Money(areaEnum.getCurrencyCode(), BigDecimal.ZERO);
        }
        return new Money(areaEnum.getCurrencyCode(), new BigDecimal(priceStr).setScale(2, RoundingMode.HALF_UP));
    }

    private void logDetailFailure(String appId, long startNanos, int fetchedRegions, int retryRounds, FailureInfo failure) {
        log.warn("detail summary: appId={}, outcome=FAILED({}), elapsedMs={}, fetchedRegions={}, retryRounds={}, detail={}",
            appId, failure.status(), elapsedMillis(startNanos), fetchedRegions, retryRounds, failure.detail());
    }

    private BizException buildFailureException(String action, FailureInfo failure) {
        return buildFailureException(action, failure.status(), failure.httpStatus(), failure.detail());
    }

    private BizException buildFailureException(
        String action,
        AppStoreHttpClient.FetchStatus status,
        int httpStatus,
        String detail
    ) {
        if (status == AppStoreHttpClient.FetchStatus.RATE_LIMITED) {
            return new BizException("Apple 请求过于频繁（429），请稍后重试");
        }
        if (status == AppStoreHttpClient.FetchStatus.REDIRECTED) {
            return new BizException("App Store 将请求重定向到 {}（HTTP {}），请检查服务器出口网络", detail, httpStatus);
        }
        if (status == AppStoreHttpClient.FetchStatus.TIMEOUT) {
            return new BizException("{}，请求超时，请稍后重试", action);
        }
        return new BizException("{}，请稍后重试", action);
    }

    private long elapsedMillis(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    private String searchFlightKey(String areaCode, String appName) {
        return areaCode.toLowerCase(Locale.ROOT) + ":" + appName.toLowerCase(Locale.ROOT);
    }

    private String searchCacheKey(String areaCode, String platform, String appName) {
        return areaCode.toLowerCase(Locale.ROOT) + ":" + platform + ":" + appName.toLowerCase(Locale.ROOT);
    }

    private String regionCacheKey(String appId, AreaEnum areaEnum) {
        return appId + ":" + areaEnum.getCode();
    }

}
