package com.springagentic.springaiagent.adapters.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.springagentic.springaiagent.core.spi.ToolExecutor;
import com.springagentic.springaiagent.core.spi.ToolRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

@Component
@ConditionalOnProperty("pim.demo.base-url")
public class PimCatalogToolExecutor implements ToolExecutor {

    public static final String TOOL = "lookup_published_pim_sku";

    private final RestClient client;
    private final ObjectMapper json = new ObjectMapper();

    public PimCatalogToolExecutor(ToolRegistry registry, @Value("${pim.demo.base-url}") URI baseUrl) {
        if (!("http".equals(baseUrl.getScheme()) || "https".equals(baseUrl.getScheme()))
                || baseUrl.getHost() == null || baseUrl.getUserInfo() != null
                || baseUrl.getQuery() != null || baseUrl.getFragment() != null) {
            throw new IllegalArgumentException("pim.demo.base-url must be an HTTP or HTTPS base URL");
        }
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(http);
        requests.setReadTimeout(Duration.ofSeconds(3));
        client = RestClient.builder().baseUrl(baseUrl.toString()).requestFactory(requests).build();
        registry.registerTool(TOOL, "Look up published demo product details and category by exact SKU.", LookupRequest.class);
    }

    @Override
    public boolean supports(String toolName) {
        return TOOL.equals(toolName);
    }

    @Override
    public String execute(String toolName, String jsonArgs) {
        if (!supports(toolName)) {
            throw new IllegalArgumentException("Unsupported PIM tool");
        }
        try {
            LookupRequest request = json.readValue(jsonArgs, LookupRequest.class);
            return json.writeValueAsString(lookup(request == null ? null : request.sku()));
        } catch (IllegalArgumentException | JsonProcessingException ex) {
            return "{\"status\":\"INVALID_INPUT\"}";
        }
    }

    public LookupResult lookup(String sku) {
        if (sku == null || sku.isBlank() || sku.length() > 100) {
            return LookupResult.withoutProduct("INVALID_INPUT", sku);
        }
        CatalogProduct product;
        try {
            product = client.get()
                    .uri(builder -> builder.path("/api/v1/catalog/published-skus")
                            .queryParam("sku", "{sku}").build(sku))
                    .retrieve().body(CatalogProduct.class);
        } catch (RestClientResponseException ex) {
            return LookupResult.withoutProduct(ex.getStatusCode().value() == 404 ? "NOT_FOUND" : "UNAVAILABLE", sku);
        } catch (RestClientException ex) {
            return LookupResult.withoutProduct("UNAVAILABLE", sku);
        }

        if (product == null || !sku.equals(product.sku())) {
            return LookupResult.withoutProduct("UNAVAILABLE", sku);
        }
        if ("NOT_PUBLISHED".equals(product.status())) {
            return LookupResult.withoutProduct("NOT_PUBLISHED", sku);
        }
        if (!"PUBLISHED".equals(product.status()) || product.productId() == null) {
            return LookupResult.withoutProduct("UNAVAILABLE", sku);
        }
        List<String> breadcrumb = readBreadcrumb(product.categoryId());
        return new LookupResult("PUBLISHED", sku, product.productId(), nonBlank(product.name()),
                nonBlank(product.description()), breadcrumb == null ? "UNAVAILABLE" : "VERIFIED", breadcrumb);
    }

    private List<String> readBreadcrumb(UUID categoryId) {
        if (categoryId == null) {
            return null;
        }
        try {
            Category leaf = client.get().uri("/api/v1/categories/{id}", categoryId)
                    .retrieve().body(Category.class);
            if (leaf == null || !categoryId.equals(leaf.id()) || nonBlank(leaf.name()) == null) {
                return null;
            }
            Category[] ancestors = client.get().uri("/api/v1/categories/{id}/ancestors", categoryId)
                    .retrieve().body(Category[].class);
            if (ancestors == null || Arrays.stream(ancestors)
                    .anyMatch(node -> node == null || node.id() == null || nonBlank(node.name()) == null)) {
                return null;
            }
            List<String> names = new ArrayList<>(Arrays.stream(ancestors)
                    .filter(node -> !categoryId.equals(node.id()))
                    .map(Category::name).toList());
            names.add(leaf.name());
            return names;
        } catch (RestClientException ex) {
            return null;
        }
    }

    private static String nonBlank(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    public record LookupRequest(String sku) {}

    private record CatalogProduct(String status, String sku, UUID productId, String name, String description, UUID categoryId) {}
    private record Category(UUID id, String name) {}
    public record LookupResult(String status, String sku, UUID productId, String name, String description,
                                String taxonomyStatus, List<String> breadcrumb) {
        static LookupResult withoutProduct(String status, String sku) {
            return new LookupResult(status, sku, null, null, null, null, null);
        }
    }
}
