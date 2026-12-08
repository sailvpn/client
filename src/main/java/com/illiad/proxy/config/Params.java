package com.illiad.proxy.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import lombok.Data;

@Component
@ConfigurationProperties("params")
@Data
public class Params {
    // Default values are set directly; Spring overrides them if found in a config file
    private int localPort = 1080;
    // default UDP port
    private int udpPort = 1081;
    private String localHost = "127.0.0.1";
    private int httpPort = 8080;
    private String remoteHost = "127.0.0.1";
    private String sni = "example.test";
    private int remotePort = 443;
    // crypto name as defined in Cryptos
    private String crypto = "SHA_256";
    private int min = 1;
    private int max = 64; // important, maximum value 128
    String secret = "xK9#mPq2vL7n$WzR";

    private String certPath = "./ca.crt";
    private String jwtTokenFile = "./token.jwt";

    // JWT auto-acquisition settings
    private String username = "alice";
    private String password = "Password123!";
    private Long expireMins = 30L; // 30 days default

    // JWT token mode: use TokenMode enum instead of raw string
    private String tokenMode = "AUTO"; // kept as raw property for Spring binding/backwards compatibility
    // JWT auto-renewal settings
    private Long renewInterval = 5L; // 30 minutes default
}
