package com.triumphinteractive.reload.agent;

/**
 * Runtime capabilities relevant to choosing an in-place reload tier.
 */
public record RuntimeCapabilities(boolean redefineSupported, boolean retransformSupported,
                                  boolean enhancedRedefinitionSupported, String vmName,
                                  String vmVendor, String vmVersion) {
}
