package sample.release.lib;

import sample.release.base.Base;

public final class Lib {
    private Lib() {}

    public static String name() {
        return "lib on " + Base.name();
    }
}
