package com.illiad.proxy;

import com.illiad.proxy.codec.socks.V5AddressDecoder;
import com.illiad.proxy.codec.socks.V5ClientEncoder;
import com.illiad.proxy.codec.socks.V5ServerEncoder;
import com.illiad.proxy.config.Params;
import com.illiad.proxy.handler.Utils;
import com.illiad.proxy.handler.udp.Udp;
import com.illiad.proxy.security.Cert;
import com.illiad.proxy.security.TokenManager;
import com.illiad.proxy.security.Secret;
import org.springframework.stereotype.Component;

/**
 * this is a helper to hold all the parameters (singleton objects)
 * the itention is to simplify class constructor
 */
@Component
public class ParamBus {
    public final Params params;
    public final HandlerNamer namer;
    public final V5ServerEncoder v5ServerEncoder;
    public final V5ClientEncoder v5ClientEncoder;
    public final V5AddressDecoder v5AddressDecoder;
    public final TokenManager tokenManager;
    public final Cert cert;
    public final Secret secret;
    public final Udp udp;
    public final Utils utils;

    public ParamBus(Params params, HandlerNamer namer, V5ServerEncoder v5ServerEncoder,
                    V5ClientEncoder v5ClientEncoder, V5AddressDecoder v5AddressDecoder,
                    TokenManager tokenManager, Cert cert, Secret secret,
                    Udp udp, Utils utils) {
        this.params = params;
        this.namer = namer;
        this.v5ServerEncoder = v5ServerEncoder;
        this.v5ClientEncoder = v5ClientEncoder;
        this.v5AddressDecoder = v5AddressDecoder;
        this.tokenManager = tokenManager;
        this.cert = cert;
        this.secret = secret;
        this.udp = udp;
        this.utils = utils;
    }
}
