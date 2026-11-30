package com.paos.transport.binder;

interface IAapService {
    String execute(String requestJson, in String[] grantedPermissions);
}
