package com.mercatus.order.domain.order.snapshot;

import java.util.List;

public record CustomerProfile(CustomerSnapshot customer, boolean active, List<ShippingAddressSnapshot> addresses,
        String identitySubject) {

    public CustomerProfile {
        addresses = List.copyOf(addresses);
    }
}
