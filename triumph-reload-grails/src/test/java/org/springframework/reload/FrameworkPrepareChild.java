package org.springframework.reload;

/**
 * Framework subclass whose constructor calls {@code prepare}, which then calls {@code super.prepare()}.
 */
public class FrameworkPrepareChild extends FrameworkPrepareParent {
    @SuppressWarnings("this-escape")
    public FrameworkPrepareChild() {
        prepare();
    }

    @Override
    protected void prepare() {
        super.prepare();
    }
}
