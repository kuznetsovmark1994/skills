package org.example.proxy;

import static org.junit.Assert.*;
import java.util.Arrays;
import org.junit.Test;

public class NetworkPolicyTest {
    @Test public void carWifiWithoutInternetNeverWinsOverMobileInternet() {
        NetworkPolicy.Link car = new NetworkPolicy.Link(1, false, false, true);
        NetworkPolicy.Link cell = new NetworkPolicy.Link(2, true, false, false);
        assertEquals(2, NetworkPolicy.choose(Arrays.asList(car, cell), 1));
    }
    @Test public void regularWifiIsPreferredWhenItHasInternet() {
        NetworkPolicy.Link wifi = new NetworkPolicy.Link(1, true, false, true);
        NetworkPolicy.Link cell = new NetworkPolicy.Link(2, true, false, false);
        assertEquals(1, NetworkPolicy.choose(Arrays.asList(wifi, cell), 1));
    }
    @Test public void vpnIsNeverSelectedAsItsOwnUpstream() {
        NetworkPolicy.Link vpn = new NetworkPolicy.Link(1, true, true, false);
        NetworkPolicy.Link cell = new NetworkPolicy.Link(2, true, false, false);
        assertEquals(2, NetworkPolicy.choose(Arrays.asList(vpn, cell), 1));
    }
    @Test public void noInternetMeansWaitInsteadOfUsingTheCarNetwork() {
        assertEquals(-1, NetworkPolicy.choose(Arrays.asList(
                new NetworkPolicy.Link(1, false, false, true)), 1));
    }
}
