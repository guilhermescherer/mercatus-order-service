package com.mercatus.order.application.order.port.in;

public record Requester(String subject, boolean privileged) {

    public boolean canAccess(String ownerSubject) {
        return privileged || (ownerSubject != null && ownerSubject.equals(subject));
    }
}
