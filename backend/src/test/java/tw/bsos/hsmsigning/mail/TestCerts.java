package tw.bsos.hsmsigning.mail;

/** 測試用的自簽憑證（CN=Test SMTP CA，P-256），私鑰沒有留下，只拿來測試讀 CA 檔。 */
final class TestCerts {
    private TestCerts() {}

    static final String SELF_SIGNED_PEM = """
        -----BEGIN CERTIFICATE-----
        MIIBZDCCAQqgAwIBAgIUf/MkB0GbfTJ5JAOgeWy1Xte8RaMwCgYIKoZIzj0EAwIw
        FzEVMBMGA1UEAwwMVGVzdCBTTVRQIENBMCAXDTI2MTIwNjA2MTkyMloYDzIxMjYx
        MTEyMDYxOTIyWjAXMRUwEwYDVQQDDAxUZXN0IFNNVFAgQ0EwWTATBgcqhkjOPQIB
        BggqhkjOPQMBBwNCAAR3n6NBftpZytqstwYkC5IpWahFcScRiqXwSdflWdIg0JgZ
        RXy9vteXoIUjBerONiltG5RrBT0HjUaNnyqULwj7ozIwMDAdBgNVHQ4EFgQUPGe4
        1uHfXRhl7SLgh0H8aj9F0EowDwYDVR0TAQH/BAUwAwEB/zAKBggqhkjOPQQDAgNI
        ADBFAiEA6bfL2kuvX3aBf7ndWgo9KaLH3140aD5a7kHQLR70h7ACIFWsjNm4zjJC
        Vn/MHPB5S0Wv4I+sY9cEqsXIEhMyvXaG
        -----END CERTIFICATE-----
        """;
}
