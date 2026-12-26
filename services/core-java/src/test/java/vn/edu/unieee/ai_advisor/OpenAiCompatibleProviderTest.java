package vn.edu.unieee.ai_advisor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import vn.edu.unieee.account.AccountFacade;
import vn.edu.unieee.ai_advisor.internal.bitmask.BitmaskConflictChecker;
import vn.edu.unieee.ai_advisor.internal.cache.NoOpSectionSeatCacheReader;
import vn.edu.unieee.ai_advisor.internal.guardrail.AiAdvisorToolContext;
import vn.edu.unieee.ai_advisor.internal.guardrail.ReadOnlyToolGuardrail;
import vn.edu.unieee.ai_advisor.internal.tools.AdvisorReadOnlyTools;
import vn.edu.unieee.catalog.CatalogFacade;
import vn.edu.unieee.common.exception.ResourceNotFoundException;
import vn.edu.unieee.registration.RegistrationFacade;

/** Proves that the settings in application.yml reach any server that speaks the OpenAI chat API. */
class OpenAiCompatibleProviderTest {

    private record Received(String path, String authorization, JsonNode body) {
    }

    @Test
    void callsTheConfiguredServerAndRunsAnAdvisorToolItAsksFor() throws Exception {
        List<Received> received = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            received.add(new Received(
                exchange.getRequestURI().getPath(),
                exchange.getRequestHeaders().getFirst("Authorization"),
                JsonMapper.shared().readTree(exchange.getRequestBody().readAllBytes())
            ));
            String message = received.size() == 1
                ? """
                    "finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"call-1",
                    "type":"function","function":{"name":"getTermPolicySummary","arguments":"{\\"termId\\":\\"\\"}"}}]}"""
                : """
                    "finish_reason":"stop","message":{"role":"assistant","content":"{\\"summary\\":\\"xin chào\\"}"}""";
            byte[] reply = ("{\"id\":\"1\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"local-model\","
                + "\"choices\":[{\"index\":0," + message + "}]}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();

        UUID termId = UUID.randomUUID();
        RegistrationFacade registration = mock(RegistrationFacade.class);
        when(registration.getActiveEnrollmentPolicy(termId))
            .thenThrow(new ResourceNotFoundException("ACTIVE_POLICY_NOT_FOUND", "none"));
        ToolCallback[] tools = new ReadOnlyToolGuardrail().verifyToolObject(new AdvisorReadOnlyTools(
            mock(AccountFacade.class), mock(CatalogFacade.class), registration,
            new BitmaskConflictChecker(), new NoOpSectionSeatCacheReader()));
        try {
            runner(
                "SPRING_AI_CHAT_PROVIDER=openai",
                "OPENAI_API_KEY=test-key",
                "OPENAI_BASE_URL=http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                "OPENAI_CHAT_MODEL=local-model",
                "OPENAI_CHAT_TEMPERATURE=0.7"
            ).run(context -> assertThat(ChatClient.builder(context.getBean(ChatModel.class)).build()
                .prompt().system("rules").user("hi")
                .tools((Object[]) tools)
                .toolContext(new AiAdvisorToolContext(UUID.randomUUID(), "SV", "sub", termId).toContextMap())
                .call().content()).isEqualTo("{\"summary\":\"xin chào\"}"));
        } finally {
            server.stop(0);
        }

        assertThat(received).hasSize(2).allSatisfy(request -> {
            assertThat(request.path()).isEqualTo("/v1/chat/completions");
            assertThat(request.authorization()).isEqualTo("Bearer test-key");
            assertThat(request.body().path("model").asString()).isEqualTo("local-model");
            assertThat(request.body().path("temperature").asDouble()).isEqualTo(0.7);
            assertThat(request.body().path("tools").size()).isEqualTo(4);
        });
        JsonNode toolResult = received.getLast().body().path("messages").values().stream().toList().getLast();
        assertThat(toolResult.path("role").asString()).isEqualTo("tool");
        assertThat(toolResult.toString()).contains("policyConfigured");
    }

    @Test
    void defaultServerIncludesTheApiVersionTheClientExpects() {
        runner().run(context -> assertThat(context.getEnvironment().getProperty("spring.ai.openai.base-url"))
            .isEqualTo("https://api.openai.com/v1"));
    }

    @Test
    void noModelIsCreatedWithoutAProvider() {
        runner().run(context -> assertThat(context).doesNotHaveBean(ChatModel.class));
    }

    private static ApplicationContextRunner runner(String... properties) {
        return new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(ToolCallingAutoConfiguration.class, OpenAiChatAutoConfiguration.class))
            .withPropertyValues(properties);
    }
}
