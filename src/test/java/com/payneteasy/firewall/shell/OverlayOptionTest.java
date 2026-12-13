package com.payneteasy.firewall.shell;

import com.payneteasy.firewall.MainL3Diagram;
import com.payneteasy.firewall.dao.ConfigDaoYaml;
import org.junit.After;
import org.junit.Test;
import picocli.CommandLine;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/** --overlay of the picocli commands is the same switch as -Dfirewall.overlay of the positional ones. */
public class OverlayOptionTest {

    @After
    public void clearProperty() {
        System.clearProperty(ConfigDaoYaml.OVERLAY_PROPERTY);
    }

    @Test
    public void theOptionSetsTheOverlayProperty() {
        new CommandLine(new MainL3Diagram()).parseArgs("some-dir", "current", "--overlay", "office");

        assertThat(System.getProperty(ConfigDaoYaml.OVERLAY_PROPERTY), is("office"));
    }

    @Test
    public void withoutTheOptionThereIsNoOverlay() {
        new CommandLine(new MainL3Diagram()).parseArgs("some-dir", "current");

        assertThat(System.getProperty(ConfigDaoYaml.OVERLAY_PROPERTY), is(nullValue()));
    }
}
