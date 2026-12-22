package com.springagentic.springaiagent.adapters.pim;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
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
public class PimPublishedSkuClient {

    private final RestClient client;

    public PimPublishedSkuClient(@Value("${pim.demo.base-url}") URI baseUrl) {
        if (!("http".equals(baseUrl.getScheme()) || "https".equals(baseUrl.getScheme()))
                || baseUrl.getHost() == null || baseUrl.getUserInfo() != null
                || baseUrl.getQuery() != null || baseUrl.getFragment() != null) {
            throw new IllegalArgumentException("pim.demo.base-url must be an HTTP or HTTPS base URL");
        }
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(http);
        requests.setReadTimeout(Duration.ofSeconds(3));
        client = RestClient.builder().baseUrl(baseUrl.toString()).requestFactory(requests).build();
    }

    public LookupResult lookup(String sku) {
        if (sku == null || sku.isBlank() || sku.length() > 100) {
            return LookupResult.withoutProduct(Status.INVALID_INPUT, sku);
        }

        CatalogProduct product;
        try {
            product = client.get()
                    .uri(builder -> builder.path("/api/v1/catalog/published-skus")
                            .queryParam("sku", "{sku}").build(sku))
                    .retrieve().body(CatalogProduct.class);
        } catch (RestClientResponseException ex) {
            Status status = ex.getStatusCode().value() == 404 ? Status.NOT_FOUND : Status.UNAVAILABLE;
            return LookupResult.withoutProduct(status, sku);
        } catch (RestClientException ex) {
            return LookupResult.withoutProduct(Status.UNAVAILABLE, sku);
        }

        if (product == null || !sku.equals(product.sku())) {
            return LookupResult.withoutProduct(Status.UNAVAILABLE, sku);
        }
        if (Status.NOT_PUBLISHED.name().equals(product.status())) {
            return LookupResult.withoutProduct(Status.NOT_PUBLISHED, sku);
        }
        if (!Status.PUBLISHED.name().equals(product.status()) || product.productId() == null) {
            return LookupResult.withoutProduct(Status.UNAVAILABLE, sku);
        }

        List<String> breadcrumb = readCurrentBreadcrumb(product.categoryId());
        TaxonomyStatus taxonomyStatus = breadcrumb == null ? TaxonomyStatus.UNAVAILABLE : TaxonomyStatus.VERIFIED;
        return new LookupResult(Status.PUBLISHED, sku, product.productId(), nonBlank(product.name()),
                nonBlank(product.description()), taxonomyStatus, breadcrumb);
    }

    private List<String> readCurrentBreadcrumb(UUID categoryId) {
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
            if (ancestors == null) {
                return null;
            }

            List<String> names = new ArrayList<>(ancestors.length + 1);
            for (Category node : ancestors) {
                if (node == null || node.id() == null || nonBlank(node.name()) == null) {
                    return null;
                }
                if (!categoryId.equals(node.id())) {
                    names.add(node.name());
                }
            }
            names.add(leaf.name());
            return names;
        } catch (RestClientException ex) {
            return null;
        }
    }

    private static String nonBlank(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private record CatalogProduct(String status, String sku, UUID productId, String name,
                                  String description, UUID categoryId) {}
    private record Category(UUID id, String name) {}

    public enum Status {
        PUBLISHED, NOT_PUBLISHED, NOT_FOUND, INVALID_INPUT, UNAVAILABLE
    }

    public enum TaxonomyStatus {
        VERIFIED, UNAVAILABLE
    }

    public record LookupResult(Status status, String sku, UUID productId, String name, String description,
                               TaxonomyStatus taxonomyStatus, List<String> breadcrumb) {
        private static LookupResult withoutProduct(Status status, String sku) {
            return new LookupResult(status, sku, null, null, null, null, null);
        }
    }
}
