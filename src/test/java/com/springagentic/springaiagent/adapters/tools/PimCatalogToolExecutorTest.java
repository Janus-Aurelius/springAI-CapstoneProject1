package com.springagentic.springaiagent.adapters.tools;

import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.client.okhttp.OpenAIOkHttpClientAsync;
import com.springagentic.springaiagent.adapters.llm.SpringAiLlmProvider;
import com.springagentic.springaiagent.adapters.pim.PimPublishedSkuClient;
import com.springagentic.springaiagent.adapters.web.PimDemoController;
import com.springagentic.springaiagent.core.spi.LlmProvider;
import com.springagentic.springaiagent.framework.config.LlmProperties;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PimCatalogToolExecutorTest {
    private static final String BOTTLE = "11111111-1111-4111-8111-111111111101";
    private static final String CATEGORY = "22222222-2222-4222-8222-222222222201";
    private static final String ROOT = "22222222-2222-4222-8222-222222222200";
    private static final String CATALOG = "/api/v1/catalog/published-skus";
    private static final String TAXONOMY = "/api/v1/categories/";

    private final List<String> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private PimPublishedSkuClient pim;
    private PimCatalogToolExecutor tool;

    @BeforeEach
    void startFixture() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        pim = new PimPublishedSkuClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
        tool = new PimCatalogToolExecutor(new JacksonToolRegistry(), pim);
    }

    @AfterEach
    void stopFixture() {
        server.stop(0);
    }

    @Test
    void readsPublishedContractThroughGetAndEncodesSku() {
        server.createContext(CATALOG, exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawQuery());
            String sku = URLDecoder.decode(exchange.getRequestURI().getRawQuery().substring(4), StandardCharsets.UTF_8);
            send(exchange, 200, published(sku));
        });
        taxonomy(200);
        var result = pim.lookup("EXT-SKU+042");
        assertThat(result.status()).isEqualTo(PimPublishedSkuClient.Status.PUBLISHED);
        assertThat(result.taxonomyStatus()).isEqualTo(PimPublishedSkuClient.TaxonomyStatus.VERIFIED);
        assertThat(result.productId()).hasToString(BOTTLE);
        assertThat(result.breadcrumb()).containsExactly("Gia dụng", "Bình nước");
        assertThat(requests).containsExactly("GET sku=EXT-SKU%2B042", "GET " + TAXONOMY + CATEGORY,
                "GET " + TAXONOMY + CATEGORY + "/ancestors");
    }

    @Test
    void rejectsModelSkuNotWrittenInQuestionAndHandlesModelFailure() {
        var model = mock(LlmProvider.class);
        when(model.structuredRequest(anyString(), eq("Tra DEMO-BTL-750"), eq(PimDemoController.Selection.class)))
                .thenReturn(new PimDemoController.Selection("DEMO-BTL"))
                .thenThrow(IllegalStateException.class);
        var controller = new PimDemoController(model, pim);
        var request = new PimDemoController.Request("Tra DEMO-BTL-750");
        assertThat(controller.chat(request).status()).isEqualTo("INVALID_INPUT");
        assertThat(controller.chat(request).status()).isEqualTo("MODEL_UNAVAILABLE");
        assertThat(requests).isEmpty();
    }

    @Test
    void stripsAnUnquotedSkuLabelCarriedOverByTheModel() {
        response(CATALOG, 200, published("DEMO-BTL-750"));
        taxonomy(200);
        var model = mock(LlmProvider.class);
        String question = "SKU DEMO-BTL-750 là sản phẩm gì?";
        when(model.structuredRequest(anyString(), eq(question), eq(PimDemoController.Selection.class)))
                .thenReturn(new PimDemoController.Selection("SKU DEMO-BTL-750"));
        var reply = new PimDemoController(model, pim).chat(new PimDemoController.Request(question));
        assertThat(reply.status()).isEqualTo("PUBLISHED");
        assertThat(reply.answer()).contains("DEMO-BTL-750", BOTTLE);
    }

    @Test
    void toolReturnsOnlyTheDeclaredFieldsAndKeepsErrorsDistinct() {
        response(CATALOG, 200, """
                {"status":"NOT_PUBLISHED","sku":"DEMO-BTL-500","name":"DRAFT_SECRET"}
                """);
        assertThat(tool.execute(PimCatalogToolExecutor.TOOL, "{\"sku\":\"DEMO-BTL-500\"}"))
                .contains("\"status\":\"NOT_PUBLISHED\"", "\"name\":null", "\"taxonomyStatus\":null")
                .doesNotContain("DRAFT_SECRET");
    }

    @Test
    @EnabledIfSystemProperty(named = "pim.test.base-url", matches = "https?://.+")
    void readsRealPimAcrossAllFixtureCasesWithScriptedSkuSelection() {
        verifyScenarios(null);
    }

    @Test
    @EnabledIfSystemProperty(named = "pim.test.live-llm", matches = "true")
    void readsRealPimAcrossAllFixtureCasesWithLiveLlm() {
        String base = System.getProperty("pim.test.llm-url", "http://127.0.0.1:11434/v1/");
        String name = System.getProperty("pim.test.llm-model", "qwen2.5:1.5b");
        String key = System.getenv().getOrDefault("PIM_TEST_LLM_KEY", "ollama");
        var options = OpenAiChatOptions.builder().model(name).temperature(0.0).build();
        var client = OpenAiChatModel.builder()
                .openAiClient(OpenAIOkHttpClient.builder().baseUrl(base).apiKey(key)
                        .maxRetries(0).timeout(Duration.ofSeconds(30)).build())
                .openAiClientAsync(OpenAIOkHttpClientAsync.builder().baseUrl(base).apiKey(key)
                        .maxRetries(0).timeout(Duration.ofSeconds(30)).build())
                .options(options).observationRegistry(ObservationRegistry.NOOP).build();
        var provider = new SpringAiLlmProvider((messages, task, context) -> client.call(new Prompt(messages, options)),
                new JacksonToolRegistry(), new LlmProperties(null, List.of(), true, Map.of()));
        verifyScenarios(provider);
    }

    private void verifyScenarios(LlmProvider live) {
        var realPim = new PimPublishedSkuClient(URI.create(System.getProperty("pim.test.base-url")));
        var outcomes = new ArrayList<String>();
        outcomes.add(check(live, realPim, "SKU DEMO-BTL-750 là sản phẩm gì và thuộc danh mục nào?", "DEMO-BTL-750",
                "PUBLISHED", "Bình giữ nhiệt 750 mL", "Gia dụng › Bình nước", BOTTLE));
        outcomes.add(check(live, realPim, "Mô tả mới nhất của DEMO-BTL-750 là gì?", "DEMO-BTL-750",
                "PUBLISHED", "Bình giữ nhiệt bằng thép không gỉ"));
        outcomes.add(check(live, realPim, "DEMO-BTL-500 có mô tả gì?", "DEMO-BTL-500",
                "NOT_PUBLISHED", "chưa có thông tin đã publish"));
        outcomes.add(check(live, realPim, "Cho tôi mô tả DEMO-MUG-300.", "DEMO-MUG-300",
                "PUBLISHED", "Ly sứ 300 mL", "Chưa có mô tả đã publish"));
        outcomes.add(check(live, realPim, "Cho tôi biết DEMO-KETTLE-1L tên gì.", "DEMO-KETTLE-1L",
                "NOT_PUBLISHED", "chưa có thông tin đã publish"));
        outcomes.add(check(live, realPim, "Tìm DEMO-NOT-FOUND.", "DEMO-NOT-FOUND",
                "NOT_FOUND", "Không tìm thấy SKU"));
        response(CATALOG, 503, "{}");
        outcomes.add(check(live, pim, "SKU DEMO-BTL-750 thuộc danh mục nào?", "DEMO-BTL-750",
                "UNAVAILABLE", "Tạm thời không thể xác minh"));
        server.removeContext(CATALOG);
        response(CATALOG, 200, published("DEMO-BTL-750"));
        taxonomy(404);
        outcomes.add(check(live, pim, "SKU DEMO-BTL-750 thuộc danh mục nào?", "DEMO-BTL-750",
                "PUBLISHED", "Bình giữ nhiệt 750 mL", "Chưa xác minh được danh mục"));
        outcomes.add(check(live, realPim, "Tra SKU EXT-SKU+042.", "EXT-SKU+042",
                "PUBLISHED", "Bình giữ nhiệt 750 mL", BOTTLE));
        assertThat(outcomes).hasSize(9).allMatch(String::isEmpty);
    }

    private String check(LlmProvider live, PimPublishedSkuClient client, String question, String sku,
                         String status, String... answerParts) {
        var model = live;
        if (model == null) {
            model = mock(LlmProvider.class);
            when(model.structuredRequest(anyString(), eq(question), eq(PimDemoController.Selection.class)))
                    .thenReturn(new PimDemoController.Selection(sku));
        }
        var result = new PimDemoController(model, client).chat(new PimDemoController.Request(question));
        if (!status.equals(result.status()) || !result.answer().contains(sku)
                || !java.util.Arrays.stream(answerParts).allMatch(result.answer()::contains)
                || result.answer().contains("bản nháp")) {
            return question + " → " + result.status();
        }
        return "";
    }

    private void taxonomy(int status) {
        response(TAXONOMY + CATEGORY, status, "{\"id\":\"" + CATEGORY + "\",\"name\":\"Bình nước\"}");
        response(TAXONOMY + CATEGORY + "/ancestors", 200, """
                [{"id":"%s","name":"Gia dụng"},{"id":"%s","name":"Bình nước"}]
                """.formatted(ROOT, CATEGORY));
    }

    private static String published(String sku) {
        return """
                {"status":"PUBLISHED","sku":"%s","productId":"%s","categoryId":"%s",
                 "name":"Bình giữ nhiệt 750 mL","description":"Bình giữ nhiệt bằng thép không gỉ"}
                """.formatted(sku, BOTTLE, CATEGORY);
    }

    private void response(String path, int status, String body) {
        server.createContext(path, exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            send(exchange, status, body);
        });
    }

    private static void send(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}
