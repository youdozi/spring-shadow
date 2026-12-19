package local.shadow.boot.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Compares an externally invoked Spring Bean method with a synchronous candidate on the same Bean. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Shadow {
    String target();

    String operation() default "";
}
