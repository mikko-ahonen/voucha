package voucha.sdk;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares a transition handler (design 38).
 *
 * <pre>{@code
 * @Transition(nodeType = "Batch", from = "ENRICHED", on = "BatchReadyForSubmission",
 *             to = "SUBMISSION_PENDING")
 * public IPersistentMap submit(NodeContext ctx, Event event) { ... }
 * }</pre>
 *
 * <p>The annotation is read at compile time and folded into the artifact, so the
 * runtime never reflects over handlers to decide what is legal.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Transition {
    String nodeType();
    String from();
    String on();
    String to();

    /** Effects this transition is permitted to create. */
    String[] effects() default {};

    /** Events this transition declares it will wait for. */
    String[] await() default {};

    /** Events this transition emits. */
    String[] emit() default {};
}
