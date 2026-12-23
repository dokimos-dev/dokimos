import com.fasterxml.jackson.databind.ObjectMapper;
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.EvalTestCaseParam;
import dev.dokimos.core.Evaluator;
import dev.dokimos.core.Example;
import dev.dokimos.core.Task;
import dev.dokimos.core.evaluators.LLMJudgeEvaluator;
import dev.dokimos.core.evaluators.agents.ToolCorrectnessEvaluator;
import dev.dokimos.springai.SpringAiSupport;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.DoubleAdder;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;

/**
 * Runs the agent against OpenAI and writes one line per run to a file. This costs money, so it starts no new
 * runs once the list price of the tokens reaches a limit.
 *
 * <p>Arguments: output file, runs per message of the unchanged app, runs per message of each changed app, and
 * the cost limit in US dollars.
 */
public final class Record {

    private static final String AGENT_MODEL = "gpt-5.4-mini";
    private static final String CHEAPER_MODEL = "gpt-4o-mini";
    private static final String JUDGE_MODEL = "gpt-4.1-mini";

    /** US dollars per million input and output tokens, on 23 December 2026. */
    private static final Map<String, double[]> PRICES = Map.of(
            AGENT_MODEL, new double[] {0.75, 4.50},
            CHEAPER_MODEL, new double[] {0.15, 0.60},
            JUDGE_MODEL, new double[] {0.40, 1.60});

    private static final DoubleAdder COST = new DoubleAdder();

    public static void main(String[] args) throws Exception {
        Path file = Path.of(args[0]);
        if (Files.exists(file)) {
            throw new IllegalArgumentException(file + " exists. Choose a new file, so that recordings do not mix.");
        }
        int unchangedRuns = Integer.parseInt(args[1]);
        int changedRuns = Integer.parseInt(args[2]);
        double limit = Double.parseDouble(args[3]);

        OpenAiApi api = OpenAiApi.builder().apiKey(System.getenv("OPENAI_API_KEY")).build();
        ChatModel agentModel = new CountingModel(api, AGENT_MODEL);
        ChatModel cheaperModel = new CountingModel(api, CHEAPER_MODEL);
        ChatModel judge = new CountingModel(api, JUDGE_MODEL);
        List<Evaluator> evaluators = List.of(
                ToolCorrectnessEvaluator.builder().build(),
                LLMJudgeEvaluator.builder()
                        .name("Correct Answer")
                        .criteria("Does the actual output give the customer the same information as the expected output?"
                                + " Extra politeness is fine. A wrong or missing fact is not.")
                        .evaluationParams(List.of(
                                EvalTestCaseParam.INPUT,
                                EvalTestCaseParam.EXPECTED_OUTPUT,
                                EvalTestCaseParam.ACTUAL_OUTPUT))
                        .threshold(0.7)
                        .judge(SpringAiSupport.asJudge(judge))
                        .build());

        List<Example> messages = Messages.all();
        ObjectMapper json = new ObjectMapper();
        ExecutorService pool = Executors.newFixedThreadPool(24);
        // Round by round, so that a run that hits the limit still covers every variant evenly.
        for (int run = 0; run < Math.max(unchangedRuns, changedRuns); run++) {
            for (SupportAgent.Variant variant : SupportAgent.Variant.values()) {
                if (run >= (variant == SupportAgent.Variant.UNCHANGED ? unchangedRuns : changedRuns)) {
                    continue;
                }
                ChatModel model = variant == SupportAgent.Variant.CHEAPER_MODEL ? cheaperModel : agentModel;
                Task task = SpringAiSupport.agentTask(SupportAgent.create(model, variant));
                for (int i = 0; i < messages.size(); i++) {
                    Example message = messages.get(i);
                    // This change can only affect messages about the one order.
                    if (variant == SupportAgent.Variant.ONE_ORDER_WRONG && !message.input().contains("1005")) {
                        continue;
                    }
                    int index = i;
                    int number = run;
                    pool.submit(() -> {
                        if (COST.sum() >= limit) {
                            return;
                        }
                        try {
                            Map<String, Object> outputs = task.run(message);
                            Map<String, Object> line = new LinkedHashMap<>();
                            line.put("variant", variant);
                            line.put("message", index);
                            line.put("run", number);
                            line.put("answer", outputs.get("output"));
                            for (Evaluator evaluator : evaluators) {
                                EvalResult result = evaluator.evaluate(message.toTestCase(outputs));
                                line.put(result.name(), result.score());
                            }
                            write(file, json.writeValueAsString(line));
                        } catch (Exception e) {
                            System.err.println(variant + " " + index + ": " + e);
                        }
                    });
                }
            }
        }
        pool.shutdown();
        pool.awaitTermination(1, TimeUnit.HOURS);
        System.out.printf("Cost at list prices: $%.3f%s%n", COST.sum(), COST.sum() >= limit ? " (stopped at the limit)" : "");
    }

    private static synchronized void write(Path file, String line) throws Exception {
        Files.write(file, List.of(line), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /** Adds the price of every call to the total. */
    private static final class CountingModel implements ChatModel {

        private final ChatModel model;
        private final double[] price;

        private CountingModel(OpenAiApi api, String name) {
            this.model = OpenAiChatModel.builder()
                    .openAiApi(api)
                    .defaultOptions(OpenAiChatOptions.builder().model(name).build())
                    .build();
            this.price = PRICES.get(name);
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            ChatResponse response = model.call(prompt);
            var usage = response.getMetadata().getUsage();
            COST.add((usage.getPromptTokens() * price[0] + usage.getCompletionTokens() * price[1]) / 1_000_000);
            return response;
        }

        @Override
        public ChatOptions getDefaultOptions() {
            return model.getDefaultOptions();
        }
    }

    private Record() {}
}
