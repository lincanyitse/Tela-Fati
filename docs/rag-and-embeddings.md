# RAG 检索底座与 Embedding 供应商

本文档介绍 Tela Fati 的检索增强（RAG）底座：`tela-fati-rag` 模块的 SPI 与纯 Java 实现、`tela-fati-local` 的 HTTP Embedding 引擎与 `ProviderEngineFactory` 供应商预设，以及如何在此基础上组合混合检索或接入外部向量库 / 厂商托管知识库。

## 目录

- [定位与模块边界](#定位与模块边界)
- [SPI 契约](#spi-契约)
- [内置纯 Java 实现](#内置纯-java-实现)
- [混合检索与重排](#混合检索与重排)
- [Embedding 供应商与 `ProviderEngineFactory`](#embedding-供应商与-providerenginefactory)
- [用法示例](#用法示例)
- [外部向量库与厂商托管知识库](#外部向量库与厂商托管知识库)
- [与下游 esp32-agent-server 的关系](#与下游-esp32-agent-server-的关系)
- [边界与后续路线](#边界与后续路线)

---

## 定位与模块边界

- **`tela-fati-rag`**（零第三方运行时依赖，仅依赖 `core`）：定义 `EmbeddingEngine` / `VectorStore` / `Reranker` / `KnowledgeBase` SPI，并提供纯 Java 实现：`TextChunker`（切块）、`KeywordIndex`（中文 bigram + 英文词 TF-IDF 关键词索引）、`InMemoryVectorStore`（余弦相似度内存向量存储）、`HybridKnowledgeBase`（向量 + 关键词混合检索）、`WeightedReranker`（本地确定性融合重排）。
- **`tela-fati-local`**：提供 HTTP Embedding 引擎实现（`OpenAiEmbeddingEngine`、`OllamaEmbeddingEngine`）与 `ProviderEngineFactory.createEmbedding(ProviderSpec)` 供应商预设（OpenAI 兼容、Ollama、阿里云百炼、火山方舟、腾讯混元）。
- **本轮不提供 Spring Boot starter 自动装配**（不改 `TelaFatiProperties` / README 配置表）；调用方（如业务应用或下游语音智能体）自行用 `ProviderEngineFactory.createEmbedding` 构造成引擎并装配 `HybridKnowledgeBase` 或 `KeywordIndex`。
- **不引第三方向量库 / 厂商 SDK / Jackson**：HTTP 仅用 JDK `HttpClient`，JSON 用自研 `Json`。

## SPI 契约

| 接口（包 `io.github.lincanyitse.telafati.rag`） | 核心方法 | 说明 |
| --- | --- | --- |
| `EmbeddingEngine extends TelaEngine` | `float[] embed(String text)`、`List<float[]> embedBatch(List<String> texts)`（默认逐条调用 `embed`）、`int dimensions()` | 文本向量化；实现需线程安全；闭源后调用抛 `IllegalStateException`；错误信息不含 `api-key`/`Authorization` |
| `VectorStore extends AutoCloseable` | `add(id, vector, metadata)`、`addAll(List<VectorRecord>)`、`remove(id)`、`search(float[] query, int topK)`、`size()`、`clear()`、`close()` | 向量存储；外部 Qdrant/Milvus/PGVector 可自行实现接入 |
| `Reranker`（函数式接口） | `List<KnowledgeHit> rerank(String query, List<KnowledgeHit> candidates, int topK)` | 重排 SPI；默认实现 `WeightedReranker`，可替换为 HTTP Rerank 客户端或交叉编码器 |
| `KnowledgeBase`（函数式接口） | `List<KnowledgeHit> search(String query, int topK)` | 知识库检索 SPI（与下游 `esp32-agent-server` 的 `KnowledgeBase` 同名同签名） |

数据模型（全部为 record）：`Document(id, title, text, metadata)`、`Chunk(id, documentId, title, text, index, startOffset)`、`VectorRecord(id, vector, metadata)`、`SearchHit(id, score, metadata)`、`KnowledgeHit(id, title, text, score)`。

## 内置纯 Java 实现

- **`TextChunker`**：参数 `TextChunker.Options(maxChars, overlapChars, splitOnSentences)`（默认 500 / 50 / true）。先复用 `core` 的 `SentenceSplitter` 按句切分（中文句号/叹号/问号、英文 `!?.`、换行、小数点保护、闭引号归属），再按 `maxChars` 拼块并保留 `overlapChars` 字符的相邻重叠；超长单句优先在空白/逗号处软切、否则硬切；`Chunk.startOffset` 相对把 CRLF 归一化为 LF 后的文本。`TextChunker.split(text[, options])` 返回块文本列表。
- **`KeywordIndex implements KnowledgeBase`**：中文汉字 bigram + 英文/数字小写词（英文词长 >= 2、单汉字保留、多汉字取 bigram）做 TF-IDF 余弦相似度，外加整句短语命中加权（`+0.25`）；支持 `add` / `addAll` / `remove` / `clear` 增量热更新（线程安全，检索读不可变快照）；`add` / `addAll` 对同一文档 ID 覆盖旧文档。分词与加权规则与下游 `esp32-agent-server` 的 `InMemoryKeywordKnowledgeBase` 对齐（改动需同步两处）。
- **`InMemoryVectorStore implements VectorStore`**：写入加锁并换入不可变快照，检索无锁读快照；余弦相似度 topK；同 ID 覆盖；维度一致校验（首个写入决定维度，后续不一致抛 `IllegalArgumentException`；`addAll` 在空库也会校验本批次维度，失败不留下半成品）；零向量查询返回空；忽略非正相似度结果。
- **`HybridKnowledgeBase implements KnowledgeBase`**：内部持有 `KeywordIndex`（构造器不接受外部 `KeywordIndex`，仅通过 `ingest(List<Document>)` 统一写入向量与关键词两路，避免双写不一致）。`ingest` 先 `TextChunker` 切块，再 `embedder.embedBatch` 批量向量化写入 `VectorStore`，同时写入内部 `KeywordIndex`；同一文档 ID 再次 `ingest` 会替换该文档旧切块（文档变短时去掉残留块），Embedding 失败时保留旧索引。检索时向量/关键词各取 `topK * candidateMultiplier`（默认 3 倍）候选，按 `HybridOptions` 融合；任一路为空自动降级为另一路；可选传入自定义 `Reranker` 做二次重排。可选默认元数据键常量 `META_TITLE` / `META_TEXT` / `META_DOCUMENT_ID` / `META_INDEX`。

## 混合检索与重排

`HybridOptions(vectorWeight, keywordWeight, fusion, rrfK, candidateMultiplier, chunkerOptions)`（默认 `0.6 / 0.4 / "weighted" / 60 / 3 / TextChunker.Options.defaults()`）：

- **`weighted`**（默认）：向量分 `clamp(cos, 0, 1)`；关键词分在本次关键词候选内做 min-max 归一化（全相等或仅 1 条时为 1）；最终分 `vectorWeight * vectorNorm + keywordWeight * keywordNorm`。
- **`rrf`**：按两路各自分数降序排名（同分按 ID 稳定排序，rank 从 1 开始），`score = vectorWeight / (k + rankV) + keywordWeight / (k + rankK)`，缺失一路该路贡献为 0；`k` 默认 60（`HybridOptions.rrfK`）。
- `WeightedReranker` 作为 `Reranker` SPI 的通用实现，对单候选列表按上述加权或 RRF 规则打分；`HybridKnowledgeBase` 的 RRF 模式在内部直接按两路独立排名调用 `WeightedReranker.rrfFuse`。

## Embedding 供应商与 `ProviderEngineFactory`

`ProviderEngineFactory.embeddingTypes()` 列出全部 type/别名；`ProviderEngineFactory.createEmbedding(new ProviderSpec(name, map))` 创建引擎。全部预设允许参数键：`type`/`preset`/`base-url`/`api-key`/`timeout-seconds`/`connect-timeout-seconds`/`strict-keys`/`model`/`dimensions`/`extra-body`（`dimensions > 0` 才下发；部分模型不支持时由服务端报错）。

| `type` 与别名 | 实现类 | 默认 `base-url` | 默认 `model` | `api-key` | 协议 |
| --- | --- | --- | --- | --- | --- |
| `openai-embedding` | `OpenAiEmbeddingEngine` | `https://api.openai.com` | `text-embedding-3-small` | 必填 | `POST /v1/embeddings`，请求 `model`/`input`/`encoding_format:"float"`/可选 `dimensions`，响应 `data[].embedding` float 数组 |
| `ollama-embedding`（别名 `ollama-embed`） | `OllamaEmbeddingEngine` | `http://localhost:11434` | `nomic-embed-text`（可改 `bge-m3` 等） | 无 | 原生 `POST /api/embed`（需要 Ollama 0.2.x+），请求 `model`/`input`，响应 `embeddings[][]` |
| `dashscope-embedding`（别名 `qwen-embedding`、`aliyun-embedding`） | `OpenAiEmbeddingEngine` | `https://dashscope.aliyuncs.com/compatible-mode/v1` | `text-embedding-v4`（兼容 `text-embedding-v3`） | 必填 | 百炼 OpenAI 兼容 `POST /embeddings` |
| `volcengine-embedding`（别名 `ark-embedding`、`doubao-embedding`） | `OpenAiEmbeddingEngine` | `https://ark.cn-beijing.volces.com/api/v3` | 必填（模型 ID / 接入点 ID，如 `doubao-embedding-large-text-240915`） | 必填 | 火山方舟 OpenAI 兼容 `POST /api/v3/embeddings` |
| `hunyuan-embedding`（别名 `tencent-embedding`） | `OpenAiEmbeddingEngine` | `https://api.hunyuan.cloud.tencent.com/v1` | `hunyuan-embedding` | 必填 | 腾讯混元 OpenAI 兼容 `POST /v1/embeddings` |

`OpenAiEmbeddingEngine` 的 `embed`/`embedBatch` 对空文本直接返回空向量且不发请求；响应仅支持 float 数组（其他格式报「不支持的 embedding 格式」）；非 200 错误带状态码与服务端 message 且不泄露 Key。`OllamaEmbeddingEngine` 对缺少 `embeddings` 或数量不匹配抛可读 `IllegalStateException`。

## 用法示例

```java
// 1) 创建 Embedding 引擎（示例：本地 Ollama bge-m3，零 API Key）
EmbeddingEngine embedder =
        ProviderEngineFactory.createEmbedding(
                new ProviderSpec("embed", Map.of("type", "ollama-embedding", "model", "bge-m3")));

// 2) 内存向量 + 关键词混合知识库
HybridKnowledgeBase kb =
        new HybridKnowledgeBase(embedder, new InMemoryVectorStore(), HybridOptions.defaults());
kb.ingest(List.of(new Document("guide", "设备指南", "怎么配置 OTA 服务器地址？")));

// 3) 检索
List<KnowledgeHit> hits = kb.search("配置 OTA", 3);

// 4) 纯关键词关键词索引（零模型离线，可作 KnowledgeBase 独立使用）
KeywordIndex keywords = new KeywordIndex(List.of(new Document("faq", "常见问题", "如何调节亮度")));
List<KnowledgeHit> kwHits = keywords.search("亮度", 3);
```

`tela.fati.providers` Map 写法（不含 starter 自动装配，需自行读取配置或直接构造 `ProviderSpec`）：

```yaml
tela:
  fati:
    providers:
      embed-ollama:
        type: ollama-embedding
        model: bge-m3
      embed-dashscope:
        type: dashscope-embedding
        api-key: ${DASHSCOPE_API_KEY:}
        model: text-embedding-v4
        dimensions: 1024
      embed-ark:
        type: volcengine-embedding
        api-key: ${ARK_API_KEY:}
        model: doubao-embedding-large-text-240915
```

## 外部向量库与厂商托管知识库

- **外部向量库**（Qdrant、Milvus、PGVector、Elasticsearch 等）：在业务侧实现 `VectorStore` 接口（`add`/`addAll`/`remove`/`search`/`size`/`clear`），传给 `HybridKnowledgeBase` 构造器即可；Tela Fati 不引入这些客户端依赖。
- **自定义 Reranker**：实现 `Reranker`（函数式接口）并在 `HybridKnowledgeBase` 构造器传入，可接 DashScope `gte-rerank`、Cohere/Jina `/v1/rerank` 或交叉编码器。
- **厂商托管知识库**（阿里云百炼知识库、火山知识库、腾讯云知识引擎等）：本轮**未内置**这些厂商的私有检索客户端；实现 `KnowledgeBase` 接口，在 `search(query, topK)` 中调用对应厂商 SDK/HTTP API 并映射成 `List<KnowledgeHit>` 即可接入。

## 与下游 esp32-agent-server 的关系

下游 `esp32-agent-server` 已有 `knowledge/InMemoryKeywordKnowledgeBase`（与 `KeywordIndex` 同一分词/加权规则）和 `search_knowledge_base` 工具（Agentic RAG），本轮不修改下游。后续下游可按 roadmap M3 P2 用 `HybridKnowledgeBase`（向量 + 关键词）替换/包装其 `KnowledgeBase`，或把 `KeywordIndex`/`TextChunker` 复用为公共实现；两者 `KnowledgeBase.search(String, int)` 签名一致，可直接互换。

## 边界与后续路线

- 本轮未做：starter 自动装配与配置项、厂商托管知识库客户端、HTTP Rerank 客户端、持久化向量库（磁盘/SQLite/Qdrant 客户端）、向量/文档并行化与 Embedding 缓存。
- 后续可在不改现有 SPI 的前提下增加：HTTP `Reranker` 实现、`KnowledgeIngestion` 热更新封装、持久化 `VectorStore` 适配示例。
