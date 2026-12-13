package com.anarchyphantoms.phantomcontrol;

import org.junit.jupiter.api.Test;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertTrue;

class AnarchyPhantomsDataExtensionTest {

    /** Plan logs an "implementation mistake" warning for any provider description longer than this. */
    private static final int PLAN_MAX_DESCRIPTION_LENGTH = 150;

    @Test
    void providerDescriptionsFitWithinPlansLimit() throws Exception {
        for (Method method : AnarchyPhantomsDataExtension.class.getDeclaredMethods()) {
            for (Annotation annotation : method.getAnnotations()) {
                Method description;
                try {
                    description = annotation.annotationType().getMethod("description");
                } catch (NoSuchMethodException e) {
                    continue;
                }
                if (description.getReturnType() != String.class) {
                    continue;
                }
                String text = (String) description.invoke(annotation);
                assertTrue(text.length() <= PLAN_MAX_DESCRIPTION_LENGTH,
                        method.getName() + " description is " + text.length()
                                + " characters (Plan's limit is " + PLAN_MAX_DESCRIPTION_LENGTH + ")");
            }
        }
    }
}
