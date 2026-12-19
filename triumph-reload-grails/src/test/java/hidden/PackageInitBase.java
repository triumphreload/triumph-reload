package hidden;

/**
 * Package-private {@code init()} is a different method from a public {@code init()} in another package.
 */
public class PackageInitBase {
    private String cached;

    @SuppressWarnings("this-escape")
    public PackageInitBase() {
        init();
    }

    void init() {
        cached = String.valueOf(this);
    }

    public final String cached() {
        return cached;
    }
}
