package example;

public class Reloadable {
    private final String origin = "constructed-before-redefinition";
    private int preservedPrimitive = 7;
    private Object preservedObject = "preserved-object";
    private String[] preservedArray = {"preserved-array"};

    public String message() {
        return "v1";
    }

    public String origin() {
        return origin;
    }

    public String preservedState() {
        return preservedPrimitive + ":" + preservedObject + ":" + preservedArray[0];
    }
}
