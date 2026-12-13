package com.payneteasy.firewall.shell;

import com.payneteasy.firewall.dao.ConfigDaoYaml;
import picocli.CommandLine;

import java.io.File;
import java.util.concurrent.Callable;

import static com.payneteasy.firewall.util.Strings.split;

public abstract class AbstractDirPrefixFilterCommand implements Callable<Integer> {

    @CommandLine.Parameters(index = "0", description = "Working directory")
    protected File dir;

    @CommandLine.Parameters(index = "1", description = "Prefix for config file. Example: current")
    protected String prefix;

    @CommandLine.Option(names = {"-f", "--filter"}, description = "Filter. Default is 'internal,ipmi,internet'")
    String filter = "internal,ipmi,internet";

    /**
     * The same switch as -Dfirewall.overlay=<name> for the positional commands: every ConfigDaoYaml the
     * command creates loads the description with overlays/<name>/ on top.
     */
    @CommandLine.Option(names = {"--overlay"}, description = "Overlay of the description: overlays/<name>/ replaces its files, e.g. office")
    void setOverlay(String aOverlay) {
        System.setProperty(ConfigDaoYaml.OVERLAY_PROPERTY, aOverlay);
    }

    protected String[] getFilterArray() {
        return split(filter, ',', ';', ' ', '\t', '\n', '\r');
    }


    protected static void runCommand(AbstractDirPrefixFilterCommand aCommand, String[] args) {
        System.exit(
                new CommandLine(
                        aCommand
                ).execute(args)
        );
    }

}
