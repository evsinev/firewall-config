package com.payneteasy.firewall.util;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Audit mode of the iptables output (-Dfirewall.audit=true): the rule set as generated, but nothing is
 * dropped - every DROP and REJECT becomes a LOG with the prefix "would-drop &lt;chain&gt;: " and every
 * chain policy is ACCEPT. Run it on the stand for a while, read the log, then switch to the real rules.
 *
 * A line-for-line rewrite of the rendered text, so it covers everything that drops - the template's own
 * rules, blocked addresses, anti-spoofing chains and customRules alike - and a rule added later to the
 * template cannot be forgotten here.
 */
public class AuditMode {

    public static final String PROPERTY = "firewall.audit";

    /** iptables limits a log prefix to 29 characters. */
    private static final int MAX_PREFIX = 29;

    private static final Pattern POLICY = Pattern.compile("^(:\\S+\\s+)DROP(\\s.*)$");
    /** The target in either spelling, -j or --jump (customRules are free text). */
    private static final Pattern RULE   = Pattern.compile("^((?:-A\\s*|--append(?:=|\\s+))(\\S+)\\s.*?)(?:-j\\s*|--jump(?:=|\\s+))(DROP|REJECT)(\\s.*)?$");

    /**
     * What the audit output must not contain: a rule line with DROP or REJECT anywhere - however its target
     * is spelt (-j DROP, -jDROP, --jump=DROP) - or a DROP policy. Deliberately broad: a rule the rewrite
     * did not understand stops the generation instead of slipping through.
     */
    public static final Pattern DROPPING = Pattern.compile("^[^#].*(?:(?<![A-Za-z])|(?<=-j))(DROP|REJECT)(?![A-Za-z])|^:\\S+\\s+DROP\\b");

    public static boolean isEnabled() {
        return Boolean.parseBoolean(System.getProperty(PROPERTY));
    }

    public static String apply(String aText) {
        StringBuilder sb = new StringBuilder(aText.length() + 1024);
        String[] lines = aText.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                sb.append('\n');
            }
            String line = applyToLine(lines[i]);
            if (DROPPING.matcher(line).find()) {
                // a spelling the rewrite does not know: refuse rather than hand out "audit" rules that drop
                throw new IllegalStateException("Audit mode cannot rewrite a dropping rule, line " + (i + 1) + ": " + line);
            }
            sb.append(line);
        }
        return sb.toString();
    }

    static String applyToLine(String aLine) {
        Matcher policy = POLICY.matcher(aLine);
        if (policy.matches()) {
            return policy.group(1) + "ACCEPT" + policy.group(2);
        }
        Matcher rule = RULE.matcher(aLine);
        if (rule.matches()) {
            String prefix = "would-drop " + rule.group(2);
            if (prefix.length() > MAX_PREFIX - 2) {
                prefix = prefix.substring(0, MAX_PREFIX - 2);
            }
            return rule.group(1) + "-j LOG --log-prefix \"" + prefix + ": \"";
        }
        return aLine;
    }
}
