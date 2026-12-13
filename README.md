# App Store Price Tracker

一个用于查询和比较不同地区 App Store 应用价格的 Spring Boot 应用。

## 项目简介

App Store Price Tracker 是一个强大的工具，可以查询不同国家/地区 App Store 中应用的价格信息。支持多国货币查询，并提供价格比较功能。

## 功能特性

- 查询指定应用在不同国家/地区的名称、开发者、价格信息
- 支持多个国家/地区的价格查询（美国、中国、台湾、香港、日本、韩国、澳大利亚、土耳其、尼日利亚、印度、巴基斯坦、巴西等）
- 内购项目价格查询
- 应用评分和描述信息
- 响应式设计，支持多终端访问
- 数据缓存机制，提高查询效率
- 首页展示站内热门应用或游戏前十名，搜索后切换为搜索结果
- 按应用累计有效查询点击，支持重复请求去重和详情失败重试
- 支持 Docker 部署

## 技术栈

### 核心技术
- **编程语言**: Java 21
- **框架**: SpringBoot 4
- **构建工具**: Maven

### 主要依赖
- **Web 框架**: spring-boot-starter-web
- **参数校验**: spring-boot-starter-validation
- **代码简化**: Lombok
- **工具库**:
  - Hutool - 综合性工具库
- **JSON 处理**: Fastjson2
- **HTML 解析**:
  - JsoupXpath - 基于 Jsoup 的 XPath 解析
  - Jsoup - HTML 文档解析

### 前端
- HTML5, CSS3, JavaScript
- 响应式设计，支持多终端访问

### 容器化
- Docker
- Docker Compose

## 安装与部署

### Docker 部署（推荐）

```bash
docker run -d -p 8080:8080 ghcr.io/hypooo/app-store-price:latest
```

或使用 Docker Compose：

```bash
docker compose up -d
```

访问 `http://localhost:8080`

### 本地运行

1. 克隆项目
```bash
git clone https://github.com/hypooo/app-store-price.git
cd app-store-price
```

2. 使用 Maven 构建项目
```bash
mvn clean package
```

3. 运行应用
```bash
java -jar target/app-store-price-x.x.x.jar
```

4. 访问应用
打开浏览器访问 `http://localhost:8080`

## 首页与搜索交互

- 初次打开时搜索框为空，列表展示“热门排行”，应用与游戏合并排序。
- 排名全站统一，应用名称和简介按所选地区展示；在首页切换地区时刷新文案。
- 输入框聚焦时直接输入，移除热门搜索词下拉；提交搜索后，列表切换为搜索结果。
- 点击应用进入全球比价；返回时恢复原来的热门列表或搜索结果。
- 支持鼠标返回侧键及浏览器前进、后退：详情返回来源列表，搜索结果可返回热门；页面返回按钮同步使用浏览器历史，返回时保留搜索结果，前进到详情时重新获取价格。
- 清空搜索会恢复并刷新热门列表；没有匹配结果时显示独立的无结果提示。
- 热门列表加载、加载失败和暂无记录分别展示对应状态，不影响主动搜索。

## 热门统计

搜索结果和热门排行的应用点击都参与计数。前端使用 [FingerprintJS](https://github.com/fingerprintjs/fingerprintjs/blob/master/docs/api.md) 获取 `visitorId`，通过详情请求的 `X-Fingerprint` 请求头传递。计数发生在外部详情请求入口，按 `appId + fingerprint` 去重并原子累计。请求头缺失或为空白时正常返回详情，但不计数；指纹加载失败或等待超过 3 秒时，前端不携带该请求头继续查询。底层详情获取方法只读取数据，避免价格对比内部调用详情方法时重复计数。详情缓存命中的新指纹仍计数，失败查询不计数。

排行名称和简介复用成功详情查询返回的各地区数据，按应用和地区分别保存，不会被其他地区的搜索文案覆盖。单个地区查询失败时保留此前成功获取的文案；所选地区没有记录时，优先使用美区，再按固定地区顺序回退。返回排行只读取内存中的数据，不额外查询 App Store。

地区文案只保留当前前十名应用，按现有 14 个地区计算最多 140 份。应用落榜后清理文案，再次入榜时从本次成功详情中重建；所有应用的累计点击数和基础信息继续保留。

同一指纹对每个应用只计数一次，重复点击、请求重试及刷新页面均不会重复累计；同一指纹查询不同应用时，各应用分别计数。去重记录不设过期时间，与累计次数一起保留至进程结束。

榜单和去重记录采用单实例内存存储，与现有缓存保持一致。服务重启后清空，多实例之间不共享统计数据。

## 缓存与请求机制

应用使用自研 SWR（Stale-While-Revalidate）内存缓存与 Java 21 原生 HTTP/2 客户端实现细粒度缓存、零等待刷新、全局限流与抗 429 重试：
- 搜索、详情与汇率统一采用「1 天软过期 + 7 天硬过期 + 容量上限（近似 LRU 淘汰）」机制并定时清理硬过期条目：新鲜期内直接命中；超过 1 天软过期但在 7 天硬过期窗口内时，立即返回上一版缓存快照并在后台单飞异步刷新，消除缓存过期后的首次加载等待；后台刷新失败（如 429 或网络抖动）保留旧缓存并进入 5 分钟冷却，避免短时间内重复冲击上游
- 搜索按归一化「地区 + 平台 + 关键词（小写）」拆分缓存（空结果维持 5 分钟硬过期，429 不缓存，上限 4,000 条）；通过全局单并发搜索闸门（含 300ms 节流与共享 429 短冷却）与 45 秒总时间预算控制 4 平台统一短退避重试，首次查询必须全部平台成功才返回，任意平台失败直接报错，下次查询自动只补查失败平台
- 详情在请求 Apple 前先预热汇率（8 秒超时，同样支持 SWR 软过期秒返与后台刷新），按「应用 + 地区」拆分缓存（200 与 404 缓存，429 不缓存，上限 14,000 条）；使用固定 3 并发线程池两轮法拉取并对 429 地区集中补查（45 秒总时间预算），首次查询必须全部地区成功（200/404）才返回，任意地区失败直接报错，下次查询自动只补查失败地区；后台异步刷新支持断点续传，成功的地区立即更新，失败地区保留旧值并冷却
- 使用 Single-Flight 在途请求合并替代常驻锁池，相同关键词或应用的并发查询共享同一次结果且用完即释放
- 仅对 429、5xx、IO 超时与 200 空壳重试；404、400/403 及非同区 3xx 重定向（例如国内直连被 302 跳往 `/cn`）立即终止并给出明确提示，前端超时对齐为 50 秒

## 注意事项

1. 本应用依赖于 App Store 的公开 API 和网页解析，如果 Apple 修改其 API 或页面结构，可能需要相应更新解析逻辑。
2. 请遵守 Apple 的服务条款，合理使用查询功能，避免过于频繁的请求。
3. 汇率数据使用实时转换，实际价格可能与 App Store 显示略有差异。

## Star History

<a href="https://www.star-history.com/?repos=hypooo%2Fapp-store-price&type=date&legend=top-left">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/image?repos=hypooo/app-store-price&type=date&theme=dark&legend=top-left" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/image?repos=hypooo/app-store-price&type=date&legend=top-left" />
   <img alt="Star History Chart" src="https://api.star-history.com/image?repos=hypooo/app-store-price&type=date&legend=top-left" />
 </picture>
</a>
