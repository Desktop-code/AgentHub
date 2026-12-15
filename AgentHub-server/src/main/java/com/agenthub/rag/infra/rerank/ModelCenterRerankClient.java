package com.agenthub.rag.infra.rerank;

import com.agenthub.common.text.SecretBrief;
import com.agenthub.model.application.ModelOutboundFactory;
import com.agenthub.model.domain.model.ModelCapability;
import com.agenthub.model.domain.model.ModelInstance;
import com.agenthub.model.domain.model.ModelProtocol;
import com.agenthub.model.domain.model.ModelProvider;
import com.agenthub.model.domain.service.NonChatOutboundMaterials;
import com.agenthub.model.domain.service.PurposeIoKind;
import com.agenthub.model.domain.service.PurposeRoute;
import com.agenthub.model.infra.adapter.DashScopeTextRerankSupport;
import com.agenthub.spi.rag.RerankClient;
import com.agenthub.spi.rag.RerankException;
import com.agenthub.spi.rag.RerankHit;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * 模型中心驱动的重排客户端。所属域：rag 的 infra。
 * <p>
 * 经 {@link ModelOutboundFactory}（同连通测矩阵）选路：当前仅 {@code DASHSCOPE×RERANK}
 * 真打 text-rerank；其余格抛「用途未适配」，禁止改打 Chat。
 */
@Component
public class ModelCenterRerankClient implements RerankClient {

    private static final Logger log = LoggerFactory.getLogger(ModelCenterRerankClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final NonChatOutboundMaterials materials;
    private final ModelOutboundFactory outbound;
    private final HttpClient httpClient;
    private final int readTimeoutMs;

    /**
     * Spring 入口。
     *
     * @param materials     嵌入 / 重排出站材料
     * @param outbound      协议×用途总闸
     * @param readTimeoutMs 读超时
     */
    @Autowired
    public ModelCenterRerankClient(NonChatOutboundMaterials materials, ModelOutboundFactory outbound,
                                   @Value("${agenthub.rag.rerank.read-timeout-ms:30000}") int readTimeoutMs) {
        this(materials, outbound,
                HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofSeconds(10))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build(),
                readTimeoutMs);
    }

    /**
     * 测试注入：可换本地 HttpServer 对应的 HttpClient。
     *
     * @param httpClient    出站客户端
     * @param readTimeoutMs 读超时
     */
    ModelCenterRerankClient(NonChatOutboundMaterials materials, ModelOutboundFactory outbound,
                            HttpClient httpClient, int readTimeoutMs) {
        this.materials = materials;
        this.outbound = outbound;
        this.httpClient = httpClient;
        this.readTimeoutMs = Math.max(readTimeoutMs, 1000);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public List<RerankHit> rerank(Long modelInstanceId, String query, List<String> documents, int topN) {
        if (documents == null || documents.isEmpty()) {
            return List.of();
        }
        NonChatOutboundMaterials.Material material = materials.load(modelInstanceId);
        ModelInstance instance = requireInstance(modelInstanceId, material);
        // 用途非法要先于供应商缺失：材料已经查过供应商，但句子顺序不能变
        ModelCapability capability = parseCapability(instance);
        ModelProvider provider = requireProvider(material);
        ModelProtocol protocol = requireProtocol(material);
        // 总闸：未适配立即失败，且下方不会拼 Chat URL。Key 放到矩阵通过之后再读
        PurposeRoute route = outbound.resolve(protocol, capability);
        if (!route.adapted() || route.kind() != PurposeIoKind.RERANK) {
            throw new RerankException(route.message());
        }
        if (protocol != ModelProtocol.DASHSCOPE) {
            throw new RerankException(route.message());
        }
        String apiKey = requireKey(material);
        String url = DashScopeTextRerankSupport.url(provider.getBaseUrl());
        Map<String, Object> body = DashScopeTextRerankSupport.requestMap(
                instance.getModelId(), query, documents, topN);
        return postAndParse(url, apiKey, body);
    }

    private List<RerankHit> postAndParse(String url, String apiKey, Map<String, Object> body) {
        byte[] payload;
        try {
            payload = JSON.writeValueAsBytes(body);
        } catch (Exception ex) {
            throw new RerankException("重排报文无法序列化", ex);
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(readTimeoutMs))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                .build();
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                throw new RerankException("重排失败：HTTP " + status + " " + brief(response.body(), apiKey));
            }
            return DashScopeTextRerankSupport.parseResults(response.body());
        } catch (RerankException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new RerankException("重排被中断", ex);
        } catch (Exception ex) {
            throw new RerankException("重排请求失败：" + ex.getClass().getSimpleName(), ex);
        }
    }

    /**
     * 把材料上的实例缺失包成重排句子。不查库。
     *
     * @param id       调用方传入的实例 id
     * @param material 已装好的材料
     * @return 未删除实例
     */
    private ModelInstance requireInstance(Long id, NonChatOutboundMaterials.Material material) {
        if (id == null) {
            throw new RerankException("未配置 Rerank 模型");
        }
        if (material.instance() == null) {
            throw new RerankException("Rerank 模型实例不存在或已删除");
        }
        return material.instance();
    }

    /**
     * 重排要先看实例上的用途，再看供应商。用途解析仍留在本客户端。
     *
     * @param instance 未删除实例
     * @return 用途枚举
     */
    private ModelCapability parseCapability(ModelInstance instance) {
        try {
            return ModelCapability.parse(instance.getCapability());
        } catch (IllegalArgumentException ex) {
            throw new RerankException("Rerank 模型用途非法：" + instance.getCapability());
        }
    }

    /**
     * 供应商和地址的句子仍留在重排侧。
     *
     * @param material 已装好的材料
     * @return 带 baseUrl 的供应商
     */
    private ModelProvider requireProvider(NonChatOutboundMaterials.Material material) {
        if (material.provider() == null) {
            throw new RerankException("Rerank 模型的供应商不存在");
        }
        if (material.missingBaseUrl()) {
            throw new RerankException("供应商未配置 baseUrl，无法重排");
        }
        return material.provider();
    }

    /**
     * 重排不区分空白和非法协议，两种都是同一句。
     *
     * @param material 已装好的材料
     * @return 已解析协议
     */
    private ModelProtocol requireProtocol(NonChatOutboundMaterials.Material material) {
        if (material.protocol() == null) {
            throw new RerankException("供应商协议非法：" + material.protocolText());
        }
        return material.protocol();
    }

    /**
     * 矩阵放行之后才读明文 Key。
     *
     * @param material 已装好的材料
     * @return 明文 Key
     */
    private String requireKey(NonChatOutboundMaterials.Material material) {
        NonChatOutboundMaterials.KeyFacts key = material.plaintextKey();
        if (key.credentialMissing()) {
            throw new RerankException("Rerank 模型的凭证不存在");
        }
        if (key.cipherBlank()) {
            throw new RerankException("Rerank 模型的凭证未配置 Key");
        }
        if (key.decryptFailed()) {
            log.warn("[RAG] 解密 Rerank 凭证失败 instanceId={}", material.instance().getId());
            throw new RerankException("Rerank 凭证解密失败，请到模型管理重置 Key");
        }
        return key.apiKey();
    }

    private static String brief(String body, String apiKey) {
        // 折行 + 抹本次 Key + 截 180，实现见 common 的 SecretBrief（原先三处逐字复制）
        return SecretBrief.brief(body, apiKey);
    }
}
