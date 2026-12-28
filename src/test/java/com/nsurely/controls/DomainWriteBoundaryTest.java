package com.nsurely.controls;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import org.junit.jupiter.api.Test;

/** The controls screen asks the controls service to write. It does not hold the entity manager or a repository. */
class DomainWriteBoundaryTest {

    @Test
    void theControlsScreenDoesNotWriteThroughTheEntityManager() {
        for (Field field : ControlController.class.getDeclaredFields()) {
            String type = field.getType().getSimpleName();
            assertThat(type).isNotEqualTo("EntityManager");
            assertThat(type.endsWith("Repository")).isFalse();
        }
    }
}
