package com.springagentic.springaiagent.adapters.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.springagentic.springaiagent.core.domain.ObservationTruncator;
import com.springagentic.springaiagent.core.domain.Plan;
import com.springagentic.springaiagent.core.domain.ReasoningResult;
import com.springagentic.springaiagent.core.domain.Step;
import com.springagentic.springaiagent.core.engine.AgentEvaluator;
import com.springagentic.springaiagent.core.engine.ExecutionEngine;
import com.springagentic.springaiagent.core.engine.Planner;
import com.springagentic.springaiagent.core.engine.Reasoner;
import com.springagentic.springaiagent.core.security.SecretRedactor;
import com.springagentic.springaiagent.core.spi.MemoryStore;
import com.springagentic.springaiagent.core.spi.ToolExecutor;
import com.springagentic.springaiagent.framework.config.LlmProperties;
import com.springagentic.springaiagent.framework.registry.AgentDefinition;
import io.opentelemetry.api.OpenTelemetry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static com.springagentic.springaiagent.adapters.tools.SemanticScenarioToolExecutor.TOOL;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SemanticScenarioToolExecutorTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SKU = "00000000-0000-4000-8000-000000000001";
    private static final String VERSION = "a".repeat(64);
    private static final String EVIDENCE = "b".repeat(64);
    private static final String DIGEST = "c".repeat(64);
    private static final String PERIOD = "2027-01-01T00:00:00Z";
    private static final String ARGS = "{\"budgetsMinor\":[0,2000000,500000]}";
    private static final String QUERY = "executeQuery";
    private static final SemanticScenarioToolExecutor.Target TARGET = new SemanticScenarioToolExecutor.Target(
            "vn-online-sku1", "semantic-lab-v1", DIGEST, SKU, VERSION, PERIOD);

    private final ToolExecutor provider = mock(ToolExecutor.class);
    private final JacksonToolRegistry registry = new JacksonToolRegistry();
    private final SemanticScenarioToolExecutor tool = new SemanticScenarioToolExecutor(registry, provider, TARGET);
    private final ObjectNode read = JSON.createObjectNode().put("code", "OK")
            .put("revision", TARGET.revision()).put("digest", DIGEST);
    private final ObjectNode sku = read.putObject("data").putObject("analyticalSku").put("skuId", SKU);
    private final ObjectNode forecast = sku.putObject("forecast").put("version", VERSION)
            .put("targetAt", PERIOD).put("stale", false).put("evidenceId", EVIDENCE);
    private final ObjectNode eligibility = sku.putObject("eligibility").put("state", "ELIGIBLE");
    private final ObjectNode reply = JSON.createObjectNode().put("contractVersion", 1).put("code", "OK");
    private final ObjectNode value = reply.putObject("value").put("evidenceId", EVIDENCE);

    @BeforeEach
    void setup() {
        var scenarios = value.putArray("scenarios");
        for (int spend : List.of(0, 2_000_000, 500_000)) {
            var scenario = scenarios.addObject().put("status", "EVALUATED").put("forecastVersion", VERSION)
                    .put("evidenceKind", "SYNTHETIC_SCENARIO")
                    .put("spendMinor", spend).put("expectedIncrementalContributionAfterMarketingMinor", -spend);
            scenario.putObject("context").put("skuId", SKU).put("market", "VN").put("channel", "ONLINE")
                    .put("horizon", "1d").put("currency", "VND");
        }
        when(provider.execute(eq(QUERY), anyString())).thenAnswer(call -> read.toString());
        when(provider.execute(eq(TOOL), anyString())).thenAnswer(call -> reply.toString());
    }

    @Test
    void onlyExposesBudgetComparisonAndPinsBothRequests() throws Exception {
        assertTrue(tool.supports(TOOL));
        assertFalse(tool.supports(QUERY));
        assertTrue(registry.getSchema(TOOL).orElseThrow().jsonSchemaParameters().contains("budgetsMinor"));
        assertTrue(registry.getSchema(QUERY).isEmpty());
        assertFalse(registry.isMutating(TOOL));
        assertEquals(reply, JSON.readTree(tool.execute(TOOL, ARGS)));

        var calls = inOrder(provider);
        var request = org.mockito.ArgumentCaptor.forClass(String.class);
        calls.verify(provider).execute(eq(QUERY), request.capture());
        var query = JSON.readTree(request.getValue());
        assertEquals(TARGET.scopeId(), query.at("/variables/scope").textValue());
        assertEquals(VERSION, query.at("/variables/version").textValue());
        assertEquals(DIGEST, query.path("digest").textValue());
        assertEquals(TARGET.revision(), query.path("revision").textValue());
        assertEquals(TARGET.scopeId(), query.path("scopeId").textValue());
        assertTrue(query.path("document").textValue().contains("analyticalSku"));
        calls.verify(provider).execute(eq(TOOL), request.capture());
        ObjectNode expected = query.deepCopy();
        expected.remove(List.of("variables", "document"));
        expected.putObject("input").put("forecastVersion", VERSION)
                .set("budgetsMinor", JSON.readTree(ARGS).get("budgetsMinor"));
        assertEquals(expected, JSON.readTree(request.getValue()));
        verifyNoMoreInteractions(provider);
    }

    @Test
    void engineReceivesOnlyBoundedFailureWhenPimIsUnavailableDespiteAnEarlierGoodTurn() {
        var planner = mock(Planner.class);
        var reasoner = mock(Reasoner.class);
        var memory = mock(MemoryStore.class);
        var allowed = List.of(TOOL);
        var agent = new AgentDefinition("sem-001", "Use only current evidence.", allowed, 0);
        var step = new Step("scenario", "Compare spend", "Current comparison");
        when(planner.createPlan(any(), anyList())).thenReturn(new Plan(List.of(step)));
        when(memory.getThreadHistory(anyString())).thenReturn(List.of());
        when(reasoner.think(any(), eq(step), eq(allowed)))
                .thenReturn(new ReasoningResult.Action(TOOL, ARGS), new ReasoningResult.FinalAnswer("Compared"),
                        new ReasoningResult.Action(TOOL, "{\"budgetsMinor\":[0,1000000,500000]}"),
                        new ReasoningResult.FinalAnswer("Cannot verify current eligibility"));
        var guards = new LlmProperties.GuardrailProperties(10, 1, 3, 10000L, 2048, List.of(), false);
        var observations = new java.util.ArrayList<String>();
        ObservationTruncator capture = (result, limit) -> {
            observations.add(result);
            return result;
        };
        var engine = new ExecutionEngine(planner, reasoner, tool, memory, capture, registry, null,
                mock(SecretRedactor.class), new LlmProperties(guards, List.of(), true, java.util.Map.of()),
                OpenTelemetry.noop().getTracer("semantic-test"), mock(AgentEvaluator.class));

        assertEquals("SUCCESS", engine.runComplexTask("ceo", "Compare budgets", agent).getStatus());
        eligibility.put("state", "UNAVAILABLE");
        assertEquals("SUCCESS", engine.runComplexTask("ceo", "Reduce the budget by half", agent).getStatus());
        assertEquals(2, observations.size());
        assertTrue(observations.getFirst().contains("spendMinor"));
        assertEquals("{\"code\":\"UNAVAILABLE\"}", observations.getLast());
        verify(provider, times(2)).execute(eq(QUERY), anyString());
        verify(provider, times(1)).execute(eq(TOOL), anyString());
        verifyNoMoreInteractions(provider);
    }

    @Test
    void neverForwardsUnreviewedFieldsFromASuccessfulScenario() throws Exception {
        var expected = reply.deepCopy();
        reply.put("internalNote", "hidden");
        value.put("privateSupply", 123);
        ((ObjectNode) value.at("/scenarios/0")).put("privateProviderNote", "hidden");
        ((ObjectNode) value.at("/scenarios/0/context")).put("internalRegion", "hidden");
        assertEquals(expected, JSON.readTree(tool.execute(TOOL, ARGS)));
    }

    @Test
    void rejectsInvalidTrustedTargetsBeforeRegistration() {
        assertThrows(IllegalArgumentException.class, () -> new SemanticScenarioToolExecutor.Target(
                TARGET.scopeId(), TARGET.revision(), DIGEST, "different", VERSION, PERIOD));
        assertThrows(IllegalArgumentException.class, () -> new SemanticScenarioToolExecutor.Target(
                TARGET.scopeId(), TARGET.revision(), DIGEST, SKU, "latest", PERIOD));
        assertThrows(IllegalArgumentException.class, () -> new SemanticScenarioToolExecutor.Target(
                TARGET.scopeId(), TARGET.revision(), "", SKU, VERSION, PERIOD));
        assertThrows(java.time.format.DateTimeParseException.class, () -> new SemanticScenarioToolExecutor.Target(
                TARGET.scopeId(), TARGET.revision(), DIGEST, SKU, VERSION, "next week"));
        verifyNoInteractions(provider);
    }

    @Test
    void rechecksTheSameForecastAfterAHoldBetweenTurns() throws Exception {
        assertEquals("OK", JSON.readTree(tool.execute(TOOL, ARGS)).path("code").asText());
        eligibility.put("state", "UNAVAILABLE");
        assertBlocked("UNAVAILABLE", tool.execute(TOOL, "{\"budgetsMinor\":[0,1000000,500000]}"));
        verify(provider, times(2)).execute(eq(QUERY), anyString());
        verify(provider, times(1)).execute(eq(TOOL), anyString());
        verifyNoMoreInteractions(provider);
    }

    @ParameterizedTest
    @ValueSource(strings = {"WITHHELD", "UNAVAILABLE", "UNKNOWN", "STALE", "eligible", "", "FUTURE_STATE"})
    void requiresAnExplicitCurrentGrant(String state) throws Exception {
        eligibility.put("state", state);
        assertReadOnly("UNAVAILABLE");
    }

    @Test
    void staleForecastRequiresRefresh() throws Exception {
        forecast.put("stale", true);
        assertReadOnly("STALE");
    }

    @ParameterizedTest
    @ValueSource(strings = {"wrongSku", "wrongPeriod", "wrongVersion", "wrongCatalog", "wrongDigest",
            "missingFlag", "stringFlag", "missingEvidence", "missingEligibility", "missingForecast", "missingRoot",
            "partialError", "errorsWithOk", "missingPublication"})
    void rejectsIncompleteOrMismatchedGraphqlEvidence(String problem) throws Exception {
        switch (problem) {
            case "wrongSku" -> sku.put("skuId", "another-sku");
            case "wrongPeriod" -> forecast.put("targetAt", "2027-01-02T00:00:00Z");
            case "wrongVersion" -> forecast.put("version", "f".repeat(64));
            case "wrongCatalog" -> read.put("revision", "semantic-lab-v2");
            case "wrongDigest" -> read.put("digest", "d".repeat(64));
            case "missingFlag" -> forecast.remove("stale");
            case "stringFlag" -> forecast.put("stale", "false");
            case "missingEvidence" -> forecast.remove("evidenceId");
            case "missingEligibility" -> sku.putNull("eligibility");
            case "missingForecast" -> sku.putNull("forecast");
            case "missingRoot" -> read.putNull("data");
            case "partialError" -> {
                sku.putNull("eligibility");
                read.put("code", "QUERY_ERROR").putArray("errors").addObject().put("code", "UNAVAILABLE");
            }
            case "errorsWithOk" -> read.putArray("errors").addObject().put("code", "DENIED");
            case "missingPublication" -> read.remove("digest");
            default -> fail(problem);
        }
        assertReadOnly("UNAVAILABLE");
    }

    @ParameterizedTest
    @CsvSource({"DENIED,DENIED", "UNKNOWN,UNKNOWN", "STALE,STALE", "UNAVAILABLE,UNAVAILABLE",
            "WITHHELD,UNAVAILABLE", "UNRECOGNIZED,UNAVAILABLE", "QUERY_ERROR,UNAVAILABLE"})
    void stopsAtTheFirstProviderErrorAndDiscardsAnyAttachedData(String code, String expected) throws Exception {
        read.put("code", code);
        assertReadOnly(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "{}", "not json", "{} {}", "{\"budgetsMinor\":[0,1]}",
            "{\"budgetsMinor\":[0,1,1]}", "{\"budgetsMinor\":[1,2,3]}", "{\"budgetsMinor\":[0,-1,2]}",
            "{\"budgetsMinor\":[0,1.5,2]}", "{\"budgetsMinor\":[0,\"1\",2]}",
            "{\"budgetsMinor\":[0,1,9007199254740992]}", "{\"budgetsMinor\":[0,1,18446744073709551616]}",
            "{\"budgetsMinor\":[0,1,2],\"scopeId\":\"other\"}",
            "{\"budgetsMinor\":[0,1,2],\"forecastVersion\":\"latest\"}",
            "{\"budgetsMinor\":[0,1,2],\"budgetsMinor\":[0,3,4]}"})
    void malformedOrInjectedInputsNeverReachProvider(String arguments) throws Exception {
        assertBlocked("INVALID_INPUT", tool.execute(TOOL, arguments));
        verifyNoInteractions(provider);
    }

    @Test
    void rejectsNullOrOversizedArgumentsBeforeReadingGold() throws Exception {
        assertBlocked("INVALID_INPUT", tool.execute(TOOL, null));
        assertBlocked("INVALID_INPUT", tool.execute(TOOL, " ".repeat(4096) + ARGS));
        verifyNoInteractions(provider);
    }

    @ParameterizedTest
    @ValueSource(strings = {"executeQuery", "evaluateScenario"})
    void enforcesUtf8ByteLimitBeforeExtractingEvidenceOrPlans(String operation) throws Exception {
        var source = operation.equals(QUERY) ? read : reply;
        source.put("unexpected", "界".repeat(1500));
        assertTrue(source.toString().length() < 4096);
        assertBlocked("UNAVAILABLE", tool.execute(TOOL, ARGS));
        verify(provider).execute(eq(QUERY), anyString());
        verify(provider, times(operation.equals(TOOL) ? 1 : 0)).execute(eq(TOOL), anyString());
        verifyNoMoreInteractions(provider);
    }

    @Test
    void honorsAProviderExpiryDuringEvaluationWithoutRetryingOrReturningAttachedPlans() throws Exception {
        reply.put("code", "STALE");
        assertBlocked("STALE", tool.execute(TOOL, ARGS));
        verify(provider).execute(eq(QUERY), anyString());
        verify(provider).execute(eq(TOOL), anyString());
        verifyNoMoreInteractions(provider);
    }

    @Test
    void cannotCallRawQueryOrLegacyToolThroughThisProfile() throws Exception {
        for (String name : List.of(QUERY, "lookup_published_pim_sku", "submitProposal")) {
            assertBlocked("DENIED", tool.execute(name, ARGS));
        }
        verifyNoInteractions(provider);
    }

    @ParameterizedTest
    @ValueSource(strings = {"badEvidence", "badVersion", "wrongSku", "wrongSpend", "missingPlan", "blocked",
            "wrongChannel", "wrongMarket", "wrongHorizon", "wrongCurrency", "wrongContract", "brokenMetric",
            "wrongEvidenceKind", "eligibilityChanged",
            "holdAfterQuery", "partialResult"})
    void suppressesMismatchedOrRevokedScenarioResults(String problem) throws Exception {
        var plan = (ObjectNode) value.at("/scenarios/1");
        switch (problem) {
            case "badEvidence" -> value.put("evidenceId", "d".repeat(64));
            case "wrongContract" -> reply.put("contractVersion", 2);
            case "wrongCurrency" -> ((ObjectNode) plan.get("context")).put("currency", "USD");
            case "wrongChannel" -> ((ObjectNode) plan.get("context")).put("channel", "RETAIL");
            case "wrongMarket" -> ((ObjectNode) plan.get("context")).put("market", "US");
            case "wrongHorizon" -> ((ObjectNode) plan.get("context")).put("horizon", "90d");
            case "brokenMetric" -> plan.putNull("expectedIncrementalContributionAfterMarketingMinor");
            case "wrongEvidenceKind" -> plan.put("evidenceKind", "OTHER");
            case "eligibilityChanged" -> value.putObject("eligibility").put("state", "UNAVAILABLE");
            case "badVersion" -> plan.put("forecastVersion", "b".repeat(64));
            case "wrongSku" -> ((ObjectNode) plan.get("context")).put("skuId", "different");
            case "wrongSpend" -> plan.put("spendMinor", 3);
            case "missingPlan" -> value.withArray("scenarios").remove(2);
            case "blocked" -> plan.put("status", "BLOCKED");
            case "holdAfterQuery" -> reply.put("code", "UNAVAILABLE");
            case "partialResult" -> reply.putArray("errors").addObject().put("code", "UNAVAILABLE");
            default -> fail(problem);
        }
        assertBlocked("UNAVAILABLE", tool.execute(TOOL, ARGS));
        verify(provider).execute(eq(QUERY), anyString());
        verify(provider).execute(eq(TOOL), anyString());
        verifyNoMoreInteractions(provider);
    }

    @ParameterizedTest
    @ValueSource(strings = {"executeQuery", "evaluateScenario"})
    void transportFailuresAndMalformedRepliesAreBounded(String operation) throws Exception {
        when(provider.execute(eq(operation), anyString())).thenReturn("invalid", "null")
                .thenThrow(new IllegalStateException("private upstream details"));
        for (int turn = 0; turn < 3; turn++) assertBlocked("UNAVAILABLE", tool.execute(TOOL, ARGS));
        verify(provider, times(3)).execute(eq(QUERY), anyString());
        verify(provider, times(operation.equals(TOOL) ? 3 : 0)).execute(eq(TOOL), anyString());
        verifyNoMoreInteractions(provider);
    }

    private void assertReadOnly(String expected) throws Exception {
        assertBlocked(expected, tool.execute(TOOL, ARGS));
        verify(provider).execute(eq(QUERY), anyString());
        verifyNoMoreInteractions(provider);
    }

    private static void assertBlocked(String expected, String response) throws Exception {
        assertEquals(JSON.createObjectNode().put("code", expected), JSON.readTree(response));
    }
}
