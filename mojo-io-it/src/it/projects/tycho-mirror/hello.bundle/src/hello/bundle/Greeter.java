package hello.bundle;

import org.eclipse.core.runtime.Assert;

public final class Greeter {
    public static String greet(String name) {
        Assert.isNotNull(name);
        return "Hello, " + name;
    }
}
