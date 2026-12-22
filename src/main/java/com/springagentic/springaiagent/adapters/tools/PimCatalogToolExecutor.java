package com.springagentic.springaiagent.adapters.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.springagentic.springaiagent.adapters.pim.PimPublishedSkuClient;
import com.springagentic.springaiagent.core.spi.ToolExecutor;
import com.springagentic.springaiagent.core.spi.ToolRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty("pim.demo.base-url")
public class PimCatalogToolExecutor implements ToolExecutor {

    public static final String TOOL = "lookup_published_pim_sku";

    private final PimPublishedSkuClient pim;
    private final ObjectMapper json = new ObjectMapper();

    public PimCatalogToolExecutor(ToolRegistry registry, PimPublishedSkuClient pim) {
        this.pim = pim;
        registry.registerTool(TOOL, "Look up released product details that PIM makes visible for one exact SKU. "
                + "The breadcrumb, when available, reflects the current Taxonomy hierarchy.", LookupRequest.class);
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
            return json.writeValueAsString(pim.lookup(request == null ? null : request.sku()));
        } catch (IllegalArgumentException | JsonProcessingException ex) {
            return "{\"status\":\"INVALID_INPUT\"}";
        }
    }

    public record LookupRequest(String sku) {}
}
