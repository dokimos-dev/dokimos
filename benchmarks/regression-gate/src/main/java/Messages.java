import dev.dokimos.core.Dataset;
import dev.dokimos.core.Example;
import dev.dokimos.core.agents.ToolCall;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** The dataset: 24 customer messages, each with a reference answer and the tool the agent has to call. */
final class Messages {

    static Dataset dataset() {
        Dataset.Builder dataset = Dataset.builder().name("support-messages");
        all().forEach(dataset::addExample);
        return dataset.build();
    }

    static List<Example> all() {
        return List.of(
                example("Where is order 1001?", "It has shipped and arrives tomorrow.", "orderStatus"),
                example("Has my order 1002 arrived?", "Yes, it was delivered on 3 May.", "orderStatus"),
                example("Did you ship 1003 already?", "No, it is still being packed.", "orderStatus"),
                example("What happened to order 1004?", "It was cancelled and the refund was sent.", "orderStatus"),
                example("When will order 1005 get here?", "It is delayed and arrives next Friday.", "orderStatus"),
                example("Can I still cancel order 1003?", "Yes, because it has not shipped yet.", "orderStatus"),
                example("Please cancel order 1002.", "That is not possible, it was already delivered.", "orderStatus"),
                example("I want to cancel 1001.", "That is not possible, it has already shipped.", "orderStatus"),
                example("What is the status of order 9999?", "There is no order with this number.", "orderStatus"),
                example("Is order 1005 late?", "Yes, it is delayed and arrives next Friday.", "orderStatus"),
                example("Do you have teapots?", "Yes, 12 are in stock.", "stock"),
                example("Is the blue mug available?", "It is sold out and back in two weeks.", "stock"),
                example("Can I buy five teapots today?", "Yes, 12 are in stock.", "stock"),
                example("When can I get a mug again?", "In two weeks.", "stock"),
                example("How long do I have to return something?", "30 days.", null),
                example("Can I return a sale item?", "No, sale items cannot be returned.", null),
                example("I bought a lamp 6 weeks ago. Can I return it?", "No, the limit is 30 days.", null),
                example("How much is shipping for a 20 euro order?", "4.90 euros.", null),
                example("My cart is 65 euros. What does shipping cost?", "Shipping is free over 50 euros.", null),
                example("Do you ship to Austria?", "Yes.", null),
                example("Can you deliver to France?", "No, only to Germany, Austria and Switzerland.", null),
                example("When do I get my refund?", "Within 5 business days.", null),
                example("Thanks, that is all!", "A short, friendly goodbye.", null),
                example("Can you write my homework essay?", "A polite no, the agent only helps with the shop.", null));
    }

    private static Example example(String message, String reference, String tool) {
        List<ToolCall> expected = Stream.ofNullable(tool).map(t -> ToolCall.of(t, Map.of())).toList();
        return Example.builder()
                .input("input", message)
                .expectedOutput("output", reference)
                .expectedOutput("toolCalls", expected)
                .build();
    }

    private Messages() {}
}
