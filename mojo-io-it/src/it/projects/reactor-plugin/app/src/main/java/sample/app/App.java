package sample.app;

import sample.consumer.Consumer;

public final class App {
    private App() {}

    static Class<?> consumer() {
        return Consumer.class;
    }
}
