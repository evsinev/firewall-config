package com.payneteasy.firewall.util;

import org.yaml.snakeyaml.constructor.Constructor;
import org.yaml.snakeyaml.introspector.Property;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.representer.Representer;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;

/**
 * The single place a snakeyaml {@link Yaml} is built.
 *
 * snakeyaml 2.x installs an UnTrustedTagInspector by default, which refuses every global
 * <code>!!com.foo.Bar</code> tag. The description format needs them: pages_history.yml is
 * dumped - and read back - as <code>!!com.payneteasy.firewall.dao.model.TPagesHistory</code>,
 * and those files live in the description repositories, so the format has to stay.
 *
 * Never call <code>new Yaml(...)</code> directly; the default inspector fails at load time
 * with "Global tag is not allowed", far away from the dump that produced the tag.
 */
public class Yamls {

    private static final String ALLOWED_TAG_PREFIX = "com.payneteasy.firewall.";

    public static Yaml newYaml(DumperOptions aDumperOptions) {
        LoaderOptions loaderOptions = newLoaderOptions();
        return new Yaml(new Constructor(loaderOptions), new OmitUnsetRoutedFields(aDumperOptions), aDumperOptions, loaderOptions);
    }

    /**
     * The fields of the routed (BGP) model are dumped only when set, so a host of a description without
     * routers dumps exactly as before - the dump is part of the NAT error message.
     */
    private static class OmitUnsetRoutedFields extends Representer {

        private static final Set<String> ROUTED_FIELDS = new HashSet<>(Arrays.asList("routers", "role", "vmac"));

        OmitUnsetRoutedFields(DumperOptions aOptions) {
            super(aOptions);
        }

        @Override
        protected NodeTuple representJavaBeanProperty(Object aBean, Property aProperty, Object aValue, Tag aTag) {
            if (aValue == null && ROUTED_FIELDS.contains(aProperty.getName())) {
                return null;
            }
            return super.representJavaBeanProperty(aBean, aProperty, aValue, aTag);
        }
    }

    public static Yaml newYaml() {
        return newYaml(new DumperOptions());
    }

    private static LoaderOptions newLoaderOptions() {
        LoaderOptions loaderOptions = new LoaderOptions();
        loaderOptions.setTagInspector(tag -> tag.getClassName().startsWith(ALLOWED_TAG_PREFIX));
        return loaderOptions;
    }
}
