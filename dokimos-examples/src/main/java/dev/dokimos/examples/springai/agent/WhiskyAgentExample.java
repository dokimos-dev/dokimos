package dev.dokimos.examples.springai.agent;

import dev.dokimos.core.Dataset;
import dev.dokimos.core.Example;
import dev.dokimos.core.Experiment;
import dev.dokimos.core.ExperimentResult;
import dev.dokimos.core.ItemResult;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.evaluators.agents.ToolCorrectnessEvaluator;
import dev.dokimos.core.evaluators.agents.ToolErrorEvaluator;
import dev.dokimos.springai.SpringAiSupport;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;

/**
 * Runs a Spring AI agent over a small dataset and checks which tools it calls.
 *
 * <p>The agent is an ordinary {@link ChatClient} with a tool. {@link
 * SpringAiSupport#agentTask(ChatClient)} runs it for each example and records its tool calls, so the
 * agent needs no changes to be evaluated.
 *
 * <p>Requires {@code OPENAI_API_KEY} at runtime. {@code WhiskyAgentEvaluationTest} runs the same
 * experiment with a scripted model and no API key.
 */
public class WhiskyAgentExample {

    public static void main(String[] args) {
        String apiKey = System.getenv("OPENAI_API_KEY");
        if (apiKey == null) {
            System.err.println("OPENAI_API_KEY not set");
            System.exit(1);
        }

        ChatModel chatModel = OpenAiChatModel.builder()
                .openAiApi(OpenAiApi.builder().apiKey(apiKey).build())
                .defaultOptions(
                        OpenAiChatOptions.builder().model("gpt-5.4-mini").build())
                .build();

        ExperimentResult result = evaluate(chatModel);

        for (ItemResult item : result.itemResults()) {
            System.out.println("Question:   " + item.example().input());
            System.out.println("Tool calls: " + item.actualOutputs().get("toolCalls"));
            System.out.println("Answer:     " + item.actualOutputs().get("output"));
            item.evalResults().forEach(eval -> System.out.printf("%s: %.2f%n", eval.name(), eval.score()));
            System.out.println();
        }
        System.out.printf("Pass rate: %.0f%%%n", result.passRate() * 100);
    }

    /**
     * Evaluates the whisky agent on the given model.
     *
     * @param chatModel the model the agent runs on
     * @return the experiment result, with one item per question
     */
    static ExperimentResult evaluate(ChatModel chatModel) {
        ChatClient agent = ChatClient.builder(chatModel)
                .defaultSystem("You help customers find a whisky. Search the catalog before you recommend one.")
                .defaultTools(new WhiskyTools(new WhiskyCatalog()))
                .build();

        return Experiment.builder()
                .name("whisky-agent")
                .dataset(questions())
                .task(SpringAiSupport.agentTask(agent))
                .evaluators(List.of(
                        ToolCorrectnessEvaluator.builder().build(),
                        ToolErrorEvaluator.builder().build()))
                .build()
                .run();
    }

    private static Dataset questions() {
        // The empty arguments are fine because ToolCorrectnessEvaluator compares only names by default.
        List<ToolCall> search = List.of(ToolCall.of("searchWhiskies", Map.of()));
        return Dataset.builder()
                .name("whisky-questions")
                .addExample(Example.builder()
                        .input("input", "Find me a peaty Islay whisky around 12 years old")
                        .expectedOutput("toolCalls", search)
                        .build())
                .addExample(Example.builder()
                        .input("input", "Which Speyside whiskies do you have?")
                        .expectedOutput("toolCalls", search)
                        .build())
                .build();
    }
}
