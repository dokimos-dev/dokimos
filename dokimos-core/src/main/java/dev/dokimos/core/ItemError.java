package dev.dokimos.core;

/**
 * An exception that stopped the task or an evaluator while an example was running, so part of the
 * item's result is missing.
 *
 * @param evaluator the name of the evaluator that threw, or null if the task threw
 * @param type the class name of the exception
 * @param message the exception message, never null (empty if absent). It comes from the code that
 *     failed, so it can contain details such as request URLs
 */
public record ItemError(String evaluator, String type, String message) {

    public ItemError {
        message = message != null ? message : "";
    }

    /**
     * Creates an error for a task that threw.
     *
     * @param error the exception
     * @return the error
     */
    public static ItemError ofTask(Throwable error) {
        return new ItemError(null, error.getClass().getName(), error.getMessage());
    }

    /**
     * Creates an error for an evaluator that threw.
     *
     * @param evaluator the evaluator name
     * @param error the exception
     * @return the error
     */
    public static ItemError ofEvaluator(String evaluator, Throwable error) {
        return new ItemError(evaluator, error.getClass().getName(), error.getMessage());
    }
}
