package com.payneteasy.firewall.util;

import com.payneteasy.firewall.dao.model.TInterface;

/**
 * IPv4 prefixes of any length, for the routed (BGP) part of the model.
 *
 * The older code compares networks by the string up to the last dot (see {@link Networks}) and
 * {@link TInterface#getLongNetmask()} knows only /24 and /16. Both stay as they are - golden files and
 * tests pin them; new code uses this class instead.
 */
public class Ipv4 {

    /** The address as an unsigned 32-bit value. */
    public static long parse(String aAddress) {
        String address = aAddress;
        int slash = address.indexOf('/');
        if (slash >= 0) {
            address = address.substring(0, slash);
        }
        String[] parts = address.split("\\.", -1);
        if (parts.length != 4) {
            throw new IllegalArgumentException("Not an IPv4 address: '" + aAddress + "'");
        }
        long value = 0;
        for (String part : parts) {
            int octet;
            try {
                octet = Integer.parseInt(part);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Not an IPv4 address: '" + aAddress + "'", e);
            }
            if (octet < 0 || octet > 255) {
                throw new IllegalArgumentException("Not an IPv4 address: '" + aAddress + "'");
            }
            value = (value << 8) | octet;
        }
        return value;
    }

    /** The prefix length of an interface: an absent netmask means /24, as everywhere in the model. */
    public static int prefixLength(TInterface aInterface) {
        if (aInterface.netmask == null) {
            return 24;
        }
        return prefixLength(aInterface.netmask, aInterface.name);
    }

    /** A dotted IPv4 address, with or without a prefix - not a DNS name, even one starting with a digit. */
    public static boolean isAddress(String aText) {
        try {
            parse(aText);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** The prefix of "10.116.0.0/16"; a bare address is a /32. */
    public static int prefixLengthOfCidr(String aCidr) {
        int slash = aCidr.indexOf('/');
        if (slash < 0) {
            return 32;
        }
        return prefixLength(aCidr.substring(slash + 1), aCidr);
    }

    private static int prefixLength(String aValue, String aWhere) {
        int prefix;
        try {
            prefix = Integer.parseInt(aValue.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Prefix length '" + aValue + "' of " + aWhere + " is not a number", e);
        }
        if (prefix < 0 || prefix > 32) {
            throw new IllegalArgumentException("Prefix length " + prefix + " of " + aWhere + " is outside 0..32");
        }
        return prefix;
    }

    public static long mask(int aPrefixLength) {
        return aPrefixLength == 0 ? 0 : (0xFFFFFFFFL << (32 - aPrefixLength)) & 0xFFFFFFFFL;
    }

    public static boolean inNetwork(String aAddress, String aNetworkAddress, int aPrefixLength) {
        long mask = mask(aPrefixLength);
        return (parse(aAddress) & mask) == (parse(aNetworkAddress) & mask);
    }

    /** "10.116.20.21" in "10.116.0.0/16". */
    public static boolean inCidr(String aAddress, String aCidr) {
        return inNetwork(aAddress, aCidr, prefixLengthOfCidr(aCidr));
    }

    /** The address belongs to the network of the interface (its address and prefix). */
    public static boolean inInterfaceNetwork(String aAddress, TInterface aInterface) {
        return inNetwork(aAddress, aInterface.ip, prefixLength(aInterface));
    }

    /** "10.117.20.0/24" for an interface 10.117.20.21 without a netmask. */
    public static String networkOf(TInterface aInterface) {
        int prefix = prefixLength(aInterface);
        return format(parse(aInterface.ip) & mask(prefix)) + "/" + prefix;
    }

    public static String format(long aValue) {
        return ((aValue >> 24) & 0xFF) + "." + ((aValue >> 16) & 0xFF) + "." + ((aValue >> 8) & 0xFF) + "." + (aValue & 0xFF);
    }
}
