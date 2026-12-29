package com.loudsight.syn.plugin.kit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.loudsight.syn.spi.SynCommand;
import java.util.List;
import java.util.ServiceLoader;
import org.junit.jupiter.api.Test;
import picocli.CommandLine.Command;

/** A repository on the default settings runs {@code script-check-conventions} over the commands the kit ships. */
class ShippedPurposesTest {

    private static final int DEFAULT_PURPOSE_MAX = 130;

    @Test
    void everyShippedPurposeFitsTheDefaultLimit() {
        List<SynCommand> commands = ServiceLoader.load(SynCommand.class).stream().map(ServiceLoader.Provider::get).toList();
        assertFalse(commands.isEmpty());

        List<String> tooLong = commands.stream()
                .map(command -> command.getClass().getAnnotation(Command.class))
                .filter(command -> String.join(" ", command.description()).length() > DEFAULT_PURPOSE_MAX)
                .map(Command::name)
                .toList();

        assertEquals(List.of(), tooLong);
    }
}
