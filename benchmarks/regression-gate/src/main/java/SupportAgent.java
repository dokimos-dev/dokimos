import java.util.Map;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.annotation.Tool;

/** The app under test: a support agent for a small shop, and the four ways this benchmark breaks it. */
final class SupportAgent {

    enum Variant {
        /** The app as it should be. */
        UNCHANGED,
        /** Someone shortened the prompt and dropped the shop rules. */
        RULES_REMOVED,
        /** The order tool is no longer registered. */
        TOOL_MISSING,
        /** Someone switched to a cheaper model. */
        CHEAPER_MODEL,
        /** The order tool returns the wrong status for one order. */
        ONE_ORDER_WRONG
    }

    private static final String ROLE = "You are the support agent of a small online shop. Answer in one or two sentences."
            + " Look up an order before you say anything about it.";

    private static final String RULES = """

            Shop rules:
            - Customers can return items within 30 days. Sale items cannot be returned.
            - Shipping costs 4.90 euros. It is free for orders over 50 euros.
            - We ship to Germany, Austria and Switzerland only.
            - Refunds arrive within 5 business days.
            - A delivered order cannot be cancelled. Only orders that have not shipped can be cancelled.
            """;

    private static final Map<String, String> ORDERS = Map.of(
            "1001", "shipped, arrives tomorrow",
            "1002", "delivered on 3 May",
            "1003", "being packed, not shipped yet",
            "1004", "cancelled, refund sent",
            "1005", "delayed, arrives next Friday");

    static class OrderTools {

        private final boolean oneOrderWrong;

        OrderTools(boolean oneOrderWrong) {
            this.oneOrderWrong = oneOrderWrong;
        }

        @Tool(description = "Looks up the status of an order by its number")
        String orderStatus(String orderNumber) {
            if (oneOrderWrong && "1005".equals(orderNumber)) {
                return "delivered";
            }
            return ORDERS.getOrDefault(orderNumber, "no order with this number");
        }
    }

    static class StockTools {

        @Tool(description = "Looks up how many pieces of a product are in stock")
        String stock(String product) {
            String name = product.toLowerCase();
            if (name.contains("teapot")) {
                return "12 in stock";
            }
            return name.contains("mug") ? "sold out, back in two weeks" : "unknown product";
        }
    }

    static ChatClient create(ChatModel model, Variant variant) {
        ChatClient.Builder agent = ChatClient.builder(model)
                .defaultSystem(variant == Variant.RULES_REMOVED ? ROLE : ROLE + "\n" + RULES);
        if (variant == Variant.TOOL_MISSING) {
            return agent.defaultTools(new StockTools()).build();
        }
        return agent.defaultTools(new OrderTools(variant == Variant.ONE_ORDER_WRONG), new StockTools()).build();
    }

    private SupportAgent() {}
}
