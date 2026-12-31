package com.springagentic.springaiagent.adapters.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.springagentic.springaiagent.core.spi.ToolExecutor;
import com.springagentic.springaiagent.core.spi.ToolRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * SEM-001 Gold lab only. Create one executor per authorized task with a private
 * provider and registry. The model supplies budgets, never identity or evidence.
 */
public final class SemanticScenarioToolExecutor implements ToolExecutor {
    public static final String TOOL = "evaluateScenario";
    private static final int MAX_BYTES = 4096;
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    private static final String CONTRIBUTION = "expectedIncrementalContributionAfterMarketingMinor";
    private static final List<String> PLAN_FIELDS = List.of(
            "status", "forecastVersion", "spendMinor", "evidenceKind", CONTRIBUTION);
    private static final List<String> CONTEXT_FIELDS = List.of("skuId", "market", "channel", "horizon", "currency");
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final String QUERY = """
            query ScenarioGate($scope: ID!, $version: ID!) {
              analyticalSku(scopeId: $scope) {
                skuId
                forecast(version: $version) { version targetAt stale evidenceId }
                eligibility { state }
              }
            }
            """;

    /** Server-side scope mapping and pinned publication/forecast from authorized discovery. */
    public record Target(String scopeId, String revision, String digest, String skuId,
                         String forecastVersion, String targetAt) {
        public Target {
            if (!scopeId.matches("[a-zA-Z0-9._-]{1,96}") || revision.isBlank()
                    || !skuId.matches("(?i)[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
                    || !digest.matches("[0-9a-f]{64}") || !forecastVersion.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Invalid semantic Gold target");
            }
            Instant.parse(targetAt);
        }

        private ObjectNode request() {
            return JSON.createObjectNode().put("scopeId", scopeId).put("revision", revision).put("digest", digest);
        }
    }

    private final Target target;
    private final ToolExecutor provider;

    public SemanticScenarioToolExecutor(ToolRegistry registry, ToolExecutor provider, Target target) {
        this.provider = Objects.requireNonNull(provider);
        this.target = Objects.requireNonNull(target);
        registry.registerTool(TOOL, """
                Compare three synthetic daily marketing budgets (VN, ONLINE, VND) for the authorized SKU.
                The incremental contribution after marketing is not net profit.
                Start with zero and supply two distinct positive alternatives. Only OK permits a comparison.
                On any other code, withhold the recommendation and explain the missing verification.
                """, Budgets.class);
    }

    public record Budgets(long[] budgetsMinor) {}

    @Override
    public boolean supports(String name) {
        return TOOL.equals(name);
    }

    @Override
    public String execute(String name, String arguments) {
        if (!supports(name)) return failure("DENIED");
        if (arguments == null || exceedsEnvelope(arguments)) return failure("INVALID_INPUT");
        JsonNode budgets;
        try {
            JsonNode args = JSON.readTree(arguments);
            budgets = args.path("budgetsMinor");
            if (args.size() != 1 || !validBudgets(budgets)) return failure("INVALID_INPUT");
        } catch (IllegalArgumentException | JsonProcessingException invalid) {
            return failure("INVALID_INPUT");
        }

        try {
            // An earlier turn's eligibility never authorizes a new comparison.
            var query = target.request().put("document", QUERY);
            query.putObject("variables").put("scope", target.scopeId()).put("version", target.forecastVersion());
            JsonNode read = call("executeQuery", query);
            if (failed(read)) return failure(read.path("code").asText());
            if (!target.revision().equals(read.path("revision").textValue())
                    || !target.digest().equals(read.path("digest").textValue())) {
                return failure("UNAVAILABLE");
            }

            var sku = read.at("/data/analyticalSku");
            var forecast = sku.path("forecast");
            if (!target.skuId().equals(sku.path("skuId").textValue())
                    || !target.forecastVersion().equals(forecast.path("version").textValue())
                    || !target.targetAt().equals(forecast.path("targetAt").textValue())
                    || !forecast.path("evidenceId").asText("").matches("[0-9a-f]{64}")
                    || !forecast.path("stale").isBoolean()) {
                return failure("UNAVAILABLE");
            }
            if (!"ELIGIBLE".equals(sku.at("/eligibility/state").textValue())) return failure("UNAVAILABLE");
            if (forecast.get("stale").booleanValue()) return failure("STALE");

            // The provider rechecks current authority and supply at evaluation time.
            var request = target.request();
            request.putObject("input").put("forecastVersion", target.forecastVersion()).set("budgetsMinor", budgets);
            JsonNode reply = call(TOOL, request);
            if (failed(reply)) return failure(reply.path("code").asText());
            return checkedResult(reply, forecast.get("evidenceId"), budgets);
        } catch (JsonProcessingException | RuntimeException unavailable) {
            return failure("UNAVAILABLE");
        }
    }

    private JsonNode call(String operation, ObjectNode request) throws JsonProcessingException {
        String body = request.toString();
        if (exceedsEnvelope(body)) throw new IllegalArgumentException("SEM-001 request exceeds limit");
        String response = provider.execute(operation, body);
        if (response == null || exceedsEnvelope(response)) throw new IllegalStateException("Missing or oversized reply");
        return JSON.readTree(response);
    }

    private static boolean exceedsEnvelope(String message) {
        return message.length() > MAX_BYTES || message.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES;
    }

    private static boolean failed(JsonNode response) {
        JsonNode errors = response.get("errors");
        return !"OK".equals(response.path("code").textValue())
                || (errors != null && (!errors.isArray() || !errors.isEmpty()));
    }

    private static boolean validBudgets(JsonNode budgets) {
        if (!budgets.isArray() || budgets.size() != 3) return false;
        for (var budget : budgets) {
            if (!budget.isIntegralNumber() || !budget.canConvertToLong()
                    || budget.longValue() < 0 || budget.longValue() > MAX_SAFE_INTEGER) return false;
        }
        return budgets.get(0).longValue() == 0 && budgets.get(1).longValue() > 0
                && budgets.get(2).longValue() > 0 && budgets.get(1).longValue() != budgets.get(2).longValue();
    }

    private String checkedResult(JsonNode reply, JsonNode evidenceId, JsonNode budgets) {
        var value = reply.path("value");
        var scenarios = value.path("scenarios");
        if (!reply.path("contractVersion").isInt() || reply.get("contractVersion").intValue() != 1
                || (value.has("eligibility") && !"ELIGIBLE".equals(value.at("/eligibility/state").textValue()))
                || !evidenceId.equals(value.get("evidenceId")) || !scenarios.isArray()
                || scenarios.size() != budgets.size()) return failure("UNAVAILABLE");

        // Only release the reviewed, comparable Gold fields to the model.
        var result = JSON.createObjectNode().put("contractVersion", 1).put("code", "OK");
        var output = result.putObject("value");
        output.set("evidenceId", evidenceId);
        var plans = output.putArray("scenarios");
        for (int i = 0; i < scenarios.size(); i++) {
            var scenario = scenarios.get(i);
            var context = scenario.path("context");
            var contribution = scenario.path(CONTRIBUTION);
            if (!"EVALUATED".equals(scenario.path("status").textValue())
                    || !"SYNTHETIC_SCENARIO".equals(scenario.path("evidenceKind").textValue())
                    || !target.skuId().equals(context.path("skuId").textValue())
                    || !"VN".equals(context.path("market").textValue())
                    || !"ONLINE".equals(context.path("channel").textValue())
                    || !"1d".equals(context.path("horizon").textValue())
                    || !"VND".equals(context.path("currency").textValue())
                    || !contribution.isNumber() || !Double.isFinite(contribution.doubleValue())
                    || !target.forecastVersion().equals(scenario.path("forecastVersion").textValue())
                    || !budgets.get(i).equals(scenario.get("spendMinor"))) return failure("UNAVAILABLE");
            var plan = plans.addObject();
            PLAN_FIELDS.forEach(key -> plan.set(key, scenario.get(key)));
            var publicContext = plan.putObject("context");
            CONTEXT_FIELDS.forEach(key -> publicContext.set(key, context.get(key)));
        }
        return result.toString();
    }

    private static String failure(String code) {
        return switch (code) {
            case "DENIED", "STALE", "UNKNOWN", "INVALID_INPUT" -> "{\"code\":\"" + code + "\"}";
            default -> "{\"code\":\"UNAVAILABLE\"}";
        };
    }
}
