package sample.release.app;

/** Compiled with the tests and run by none: what shows whether a release compiled the tests again. */
final class AppCheck {
    private AppCheck() {}

    static String name() {
        return App.class.getName();
    }
}
