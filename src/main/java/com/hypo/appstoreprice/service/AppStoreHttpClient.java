package com.hypo.appstoreprice.service;

import cn.hutool.core.util.StrUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.zip.GZIPInputStream;

/**
 * Apple App Store HTTP/2 客户端（带按接口分区的全局限流、共享 429 短冷却与总时间预算控制）
 *
 * @author hypo
 */
@Slf4j
@Component
public class AppStoreHttpClient {

    private static final String USER_AGENT =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);

    private static final long MAX_REQUEST_TIMEOUT_MS = 8_000L;

    private static final long MIN_REQUEST_WINDOW_MS = 1_000L;

    private static final int MAX_REDIRECTS = 2;

    /**
     * 搜索全局单并发 + 300ms 最小节流间隔
     */
    private final EndpointGate searchGate = new EndpointGate(1, 300L);

    /**
     * 详情全局 3 并发
     */
    private final EndpointGate detailGate = new EndpointGate(3, 0L);

    private final HttpClient httpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_2)
        .connectTimeout(CONNECT_TIMEOUT)
        .followRedirects(HttpClient.Redirect.NEVER)
        .proxy(ProxySelector.getDefault())
        .build();

    public enum Endpoint {
        SEARCH,
        DETAIL
    }

    public enum FetchStatus {
        OK,
        NOT_FOUND,
        RATE_LIMITED,
        REDIRECTED,
        CLIENT_ERROR,
        SERVER_ERROR,
        IO_ERROR,
        EMPTY_SHELL,
        TIMEOUT
    }

    public record FetchResult(FetchStatus status, int httpStatus, String body, String detail, int attempts) {

        public boolean isRetryable() {
            return status == FetchStatus.RATE_LIMITED
                || status == FetchStatus.SERVER_ERROR
                || status == FetchStatus.IO_ERROR
                || status == FetchStatus.EMPTY_SHELL;
        }
    }

    public record ParsedFetchResult<T>(
        FetchStatus status,
        int httpStatus,
        T value,
        String detail,
        int attempts
    ) {
        public boolean isRetryable() {
            return status == FetchStatus.RATE_LIMITED
                || status == FetchStatus.SERVER_ERROR
                || status == FetchStatus.IO_ERROR
                || status == FetchStatus.EMPTY_SHELL;
        }
    }

    /**
     * 按总预算执行请求并解析响应；429 / 5xx / IO 超时 / 200 空壳均自动按退避重试，404 / 302 / 其他 4xx 立即终止。
     */
    public <T> ParsedFetchResult<T> fetchAndParseWithRetry(
        Endpoint endpoint,
        String url,
        boolean followAppRedirects,
        long[] retryBackoffsMs,
        long deadlineNanos,
        Function<String, T> parser
    ) {
        int attempts = 0;
        ParsedFetchResult<T> result = fetchAndParseOnce(endpoint, url, followAppRedirects, deadlineNanos, parser, ++attempts);
        if (!result.isRetryable() || retryBackoffsMs == null || retryBackoffsMs.length == 0) {
            return result;
        }
        for (int i = 0; i < retryBackoffsMs.length; i++) {
            long delayMs = applyJitter(retryBackoffsMs[i]);
            long remainingMs = remainingMillis(deadlineNanos);
            if (remainingMs - delayMs < MIN_REQUEST_WINDOW_MS) {
                log.warn("stop retry due to deadline budget, endpoint={}, status={}, remainingMs={}, attempts={}, url={}",
                    endpoint, result.status(), remainingMs, attempts, url);
                return new ParsedFetchResult<>(FetchStatus.TIMEOUT, result.httpStatus(), null,
                    "查询超时（" + result.detail() + "）", attempts);
            }
            log.warn("retry #{}/{} after {}ms, endpoint={}, status={}, http={}, url={}",
                i + 1, retryBackoffsMs.length, delayMs, endpoint, result.status(), result.httpStatus(), url);
            if (result.status() == FetchStatus.RATE_LIMITED) {
                // 429 冷却统一交由全局闸门调度，避免多用户并发时外层退避与全局冷却双层叠加睡眠
                gateFor(endpoint).pushCooldown(delayMs);
            } else if (!sleepQuietly(delayMs)) {
                return new ParsedFetchResult<>(FetchStatus.IO_ERROR, -1, null, "请求被中断", attempts);
            }
            result = fetchAndParseOnce(endpoint, url, followAppRedirects, deadlineNanos, parser, ++attempts);
            if (!result.isRetryable()) {
                return result;
            }
        }
        return result;
    }

    /**
     * 执行单次请求并解析（供详情页两轮法使用；不原地睡眠重试）。
     */
    public <T> ParsedFetchResult<T> fetchAndParseOnce(
        Endpoint endpoint,
        String url,
        boolean followAppRedirects,
        long deadlineNanos,
        Function<String, T> parser
    ) {
        return fetchAndParseOnce(endpoint, url, followAppRedirects, deadlineNanos, parser, 1);
    }

    private <T> ParsedFetchResult<T> fetchAndParseOnce(
        Endpoint endpoint,
        String url,
        boolean followAppRedirects,
        long deadlineNanos,
        Function<String, T> parser,
        int attemptNumber
    ) {
        FetchResult raw = getOnce(endpoint, url, followAppRedirects, deadlineNanos, attemptNumber);
        if (raw.status() != FetchStatus.OK) {
            return new ParsedFetchResult<>(raw.status(), raw.httpStatus(), null, raw.detail(), attemptNumber);
        }
        T parsed = parser.apply(raw.body());
        if (parsed == null) {
            log.warn("Apple HTTP 200 empty shell / parse miss, endpoint={}, attempt={}, url={}", endpoint, attemptNumber, url);
            return new ParsedFetchResult<>(FetchStatus.EMPTY_SHELL, raw.httpStatus(), null, "页面未返回完整应用数据", attemptNumber);
        }
        return new ParsedFetchResult<>(FetchStatus.OK, raw.httpStatus(), parsed, null, attemptNumber);
    }

    /**
     * 执行受全局闸门和总预算约束的单次 GET 请求
     */
    private FetchResult getOnce(
        Endpoint endpoint,
        String url,
        boolean followAppRedirects,
        long deadlineNanos,
        int attemptNumber
    ) {
        EndpointGate gate = gateFor(endpoint);
        if (!gate.acquire(deadlineNanos)) {
            if (Thread.currentThread().isInterrupted()) {
                return new FetchResult(FetchStatus.IO_ERROR, -1, null, "请求被中断", attemptNumber);
            }
            return new FetchResult(FetchStatus.TIMEOUT, -1, null, "等待请求预算超时", attemptNumber);
        }
        try {
            URI currentUri = URI.create(url);
            URI originalUri = currentUri;
            long startNanos = System.nanoTime();

            for (int redirectCount = 0; redirectCount <= MAX_REDIRECTS; redirectCount++) {
                long remainingMs = remainingMillis(deadlineNanos);
                if (remainingMs < MIN_REQUEST_WINDOW_MS) {
                    return new FetchResult(FetchStatus.TIMEOUT, -1, null, "请求总预算耗尽", attemptNumber);
                }
                long reqTimeoutMs = Math.min(MAX_REQUEST_TIMEOUT_MS, remainingMs);
                HttpRequest request = buildRequest(currentUri, reqTimeoutMs);
                HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
                int status = response.statusCode();

                if (status >= 200 && status < 300) {
                    gate.onSuccess();
                    String body = decodeBody(response);
                    return new FetchResult(FetchStatus.OK, status, body, null, attemptNumber);
                }
                if (status == 429) {
                    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
                    if (endpoint == Endpoint.DETAIL) {
                        // 详情第 1 轮不原地重试，遇到 429 时给同池其他地区加 600ms 共享短冷却
                        gate.pushCooldown(applyJitter(600L));
                    }
                    log.warn("Apple HTTP 429 ({}ms), endpoint={}, url={}", elapsedMs, endpoint, currentUri);
                    return new FetchResult(FetchStatus.RATE_LIMITED, status, null, "Apple 请求过于频繁（429）", attemptNumber);
                }
                if (status == 404) {
                    gate.onSuccess();
                    return new FetchResult(FetchStatus.NOT_FOUND, status, null, "404", attemptNumber);
                }
                if (status >= 300 && status < 400) {
                    String location = response.headers().firstValue("location").orElse(null);
                    if (StrUtil.isBlank(location)) {
                        return new FetchResult(FetchStatus.REDIRECTED, status, null, "HTTP " + status, attemptNumber);
                    }
                    URI target = currentUri.resolve(location);
                    if (followAppRedirects && isSameAppRedirect(originalUri, target)) {
                        currentUri = target;
                        continue;
                    }
                    log.warn("unexpected redirect http={} to={}, endpoint={}, url={}", status, target, endpoint, currentUri);
                    return new FetchResult(FetchStatus.REDIRECTED, status, null, target.getPath(), attemptNumber);
                }
                if (status >= 400 && status < 500) {
                    log.warn("Apple HTTP {} (non-retryable 4xx), endpoint={}, url={}", status, endpoint, currentUri);
                    return new FetchResult(FetchStatus.CLIENT_ERROR, status, null, "HTTP " + status, attemptNumber);
                }
                log.warn("Apple HTTP {}, endpoint={}, url={}", status, endpoint, currentUri);
                return new FetchResult(FetchStatus.SERVER_ERROR, status, null, "HTTP " + status, attemptNumber);
            }
            return new FetchResult(FetchStatus.REDIRECTED, 302, null, "重定向次数过多", attemptNumber);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new FetchResult(FetchStatus.IO_ERROR, -1, null, "请求被中断", attemptNumber);
        } catch (IllegalArgumentException e) {
            log.warn("invalid Apple request URL: {}, reason={}", url, e.getMessage());
            return new FetchResult(FetchStatus.CLIENT_ERROR, 400, null, "非法请求地址", attemptNumber);
        } catch (IOException e) {
            log.warn("Apple request IO error: {}, endpoint={}, url={}", e.toString(), endpoint, url);
            return new FetchResult(FetchStatus.IO_ERROR, -1, null, e.getClass().getSimpleName(), attemptNumber);
        } catch (RuntimeException e) {
            log.warn("Apple request failed: {}, endpoint={}, url={}", e.toString(), endpoint, url);
            return new FetchResult(FetchStatus.IO_ERROR, -1, null, e.getMessage(), attemptNumber);
        } finally {
            gate.release();
        }
    }

    public long remainingMillis(long deadlineNanos) {
        if (deadlineNanos <= 0) {
            return Long.MAX_VALUE;
        }
        return (deadlineNanos - System.nanoTime()) / 1_000_000L;
    }

    /**
     * 对间隔施加 ±20% 随机抖动，打散并发重试时机
     */
    public long applyJitter(long baseMs) {
        if (baseMs <= 0) {
            return 0L;
        }
        double factor = ThreadLocalRandom.current().nextDouble(0.8, 1.2);
        return Math.max(50L, Math.round(baseMs * factor));
    }

    public boolean sleepQuietly(long millis) {
        if (millis <= 0) {
            return true;
        }
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private HttpRequest buildRequest(URI uri, long timeoutMs) {
        return HttpRequest.newBuilder(uri)
            .GET()
            .timeout(Duration.ofMillis(timeoutMs))
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Accept-Encoding", "gzip")
            .header("Sec-Fetch-Dest", "document")
            .header("Sec-Fetch-Mode", "navigate")
            .header("Sec-Fetch-Site", "none")
            .header("Sec-Fetch-User", "?1")
            .header("Upgrade-Insecure-Requests", "1")
            .build();
    }

    private String decodeBody(HttpResponse<byte[]> response) throws IOException {
        byte[] raw = response.body();
        if (raw == null || raw.length == 0) {
            return StrUtil.EMPTY;
        }
        String encoding = response.headers().firstValue("content-encoding").orElse(StrUtil.EMPTY);
        if (StrUtil.containsIgnoreCase(encoding, "gzip")) {
            try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(raw))) {
                return new String(gzip.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        return new String(raw, StandardCharsets.UTF_8);
    }

    /**
     * 仅允许同域名、同地区、同 appId 的规范化链接跳转（如 /us/app/id123 -> /us/app/slug/id123），
     * 拒绝跳往 /cn 或商店首页等跨区重定向。
     */
    private boolean isSameAppRedirect(URI origin, URI target) {
        if (origin.getPath() == null || target.getPath() == null) {
            return false;
        }
        if (!StrUtil.equalsIgnoreCase(origin.getScheme(), target.getScheme())
            || !StrUtil.equalsIgnoreCase(origin.getAuthority(), target.getAuthority())) {
            return false;
        }
        String originPath = origin.getPath();
        int lastSlash = originPath.lastIndexOf('/');
        if (lastSlash <= 0) {
            return false;
        }
        String prefix = originPath.substring(0, lastSlash + 1);
        String suffix = originPath.substring(lastSlash);
        return target.getPath().startsWith(prefix) && target.getPath().endsWith(suffix);
    }

    private EndpointGate gateFor(Endpoint endpoint) {
        return endpoint == Endpoint.SEARCH ? searchGate : detailGate;
    }

    /**
     * 按接口维度共享的全局并发闸门、最小节流间隔与共享 429 冷却。
     */
    private final class EndpointGate {

        private final Semaphore permits;
        private final long minIntervalMs;
        private final AtomicLong nextAllowedNanos = new AtomicLong(0L);

        private EndpointGate(int maxConcurrency, long minIntervalMs) {
            this.permits = new Semaphore(maxConcurrency, true);
            this.minIntervalMs = minIntervalMs;
        }

        private boolean acquire(long deadlineNanos) {
            long waitBudgetMs = remainingMillis(deadlineNanos) - MIN_REQUEST_WINDOW_MS;
            if (waitBudgetMs <= 0) {
                return false;
            }
            boolean acquired = false;
            try {
                acquired = permits.tryAcquire(waitBudgetMs, TimeUnit.MILLISECONDS);
                if (!acquired) {
                    return false;
                }
                while (true) {
                    long now = System.nanoTime();
                    long earliest = nextAllowedNanos.get();
                    long sleepMs = (earliest - now) / 1_000_000L;
                    if (sleepMs <= 0) {
                        if (minIntervalMs > 0) {
                            long next = now + Duration.ofMillis(applyJitter(minIntervalMs)).toNanos();
                            nextAllowedNanos.accumulateAndGet(next, Math::max);
                        }
                        return true;
                    }
                    long remainingMs = remainingMillis(deadlineNanos);
                    if (remainingMs - sleepMs < MIN_REQUEST_WINDOW_MS) {
                        permits.release();
                        return false;
                    }
                    if (!sleepQuietly(sleepMs)) {
                        permits.release();
                        return false;
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (acquired) {
                    permits.release();
                }
                return false;
            }
        }

        private void release() {
            permits.release();
        }

        private void onSuccess() {
            // 请求成功后不再延长额外冷却，保持正常节流节奏
        }

        private void pushCooldown(long cooldownMs) {
            if (cooldownMs <= 0) {
                return;
            }
            long until = System.nanoTime() + Duration.ofMillis(cooldownMs).toNanos();
            nextAllowedNanos.accumulateAndGet(until, Math::max);
        }
    }

}
