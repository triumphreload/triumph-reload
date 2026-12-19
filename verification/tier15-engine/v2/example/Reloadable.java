package example;

public class Reloadable {
    private final String origin = "constructed-before-redefinition";
    private int preservedPrimitive = 7;
    private Object preservedObject = "preserved-object";
    private String[] preservedArray = {"preserved-array"};
    private int addedPrimitive;
    private Object addedObject;
    private String[] addedArray;

    public String message() {
        return "v2-enhanced";
    }

    public String origin() {
        return origin;
    }

    public String preservedState() {
        return preservedPrimitive + ":" + preservedObject + ":" + preservedArray[0];
    }

    public String addedMethod() {
        return "added-method-is-live";
    }

    public String addedDefaults() {
        return addedPrimitive + ":" + addedObject + ":" + addedArray;
    }

    public String methodWithParameters(final String object, final int primitive, final String[] array) {
        return object + ":" + primitive + ":" + array[0];
    }

    public void addedVoidMethod(final Object value) {
        addedObject = value;
    }

    public static String addedStaticMethod(final long primitive, final Object object) {
        return primitive + ":" + object;
    }
}
