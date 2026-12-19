package sample.subset.app;

import sample.subset.lib.Lib;

public final class App {
    private App() {}

    public static String name() {
        return "app of " + Lib.name();
    }
}
