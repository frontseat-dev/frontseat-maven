package hello.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;

import hello.bundle.Greeter;
import org.junit.jupiter.api.Test;

class GreeterTest {
    @Test
    void greets() {
        assertEquals("Hello, OSGi", Greeter.greet("OSGi"));
    }
}
