package com.triumphinteractive.reload.verification;

import java.io.IOException;

@FunctionalInterface
public interface CommandExecutor {
    ProcessResult execute(CommandSpec command) throws IOException;
}
