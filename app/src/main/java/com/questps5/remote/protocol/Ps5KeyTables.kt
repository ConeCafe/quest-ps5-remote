package com.questps5.remote.protocol

import java.util.Base64

/**
 * PlayStation 5 Remote Play wire-protocol static key-derivation tables (RP-Version 1.0).
 */
internal object Ps5KeyTables {
    val hmacKeyPs5: ByteArray by lazy { Base64.getDecoder().decode(HMAC_KEY_PS5_B64) }
    val keysAPs5: ByteArray by lazy { Base64.getDecoder().decode(KEYS_A_PS5_B64) }
    val keysBPs5: ByteArray by lazy { Base64.getDecoder().decode(KEYS_B_PS5_B64) }
    val registKeys0Ps5: ByteArray by lazy { Base64.getDecoder().decode(REGIST_KEYS_0_PS5_B64) }
    val registKeys1Ps5: ByteArray by lazy { Base64.getDecoder().decode(REGIST_KEYS_1_PS5_B64) }

    private const val HMAC_KEY_PS5_B64 = "RkaHs0nKjOhZxScPXXpp1g=="

    private const val REGIST_KEYS_0_PS5_B64 =
        "JNjCaUxneHHuMb0rg7IdYcmnju2a02prXMg1eack4hcGYC7f9NsnEFXZ6hZOkAy/QG9UpTFwLV0eJ983QLqdXf/hBXCA1LfC" +
        "ln8vQutaCN7BtVIV9rXy2Wmlx8R/RmSk/UaYp+Eqjm+vZUIoucJvPuPkTuRbnWAQuFqwfQQMTCR4vbi624/joHVtKMIzWzKD" +
        "3VGwpY0JZuRcuHAL5oIUttKwwuBV84StnTr4d/Wdmql98UUbm1Ul2MH/A6VICxsZDL3gzUjzLJkZ1ri71jVDb3Hj7z6XuOlA" +
        "qEfg4AEWnafllEsd0oCif/KYEDgNuFbDektMhewvI4mv1bqarbBhnFG0bQJJJqQ0hCA1MCMKRxQyGpYO6A+WltS6aDpnFXTg" +
        "1mBMaFBzFC8RWazIMtHbTIqUdTNh0dT9qmphaNiuMU+4B3snD/kLsMJks3Lqi4dACbSCtK12+TYFYInIIOul8VELJ6fwdoSW" +
        "67EuwoUovEg01AGNWyVU4MRPoPqZjW16ZLGpXaT59SLrmvSoenhLf+KLBFBDfSYtGZg4ak8tMBUuT825zp6NEsn+M4uEzltA" +
        "439ybWyKap5U8eNkXW5/rBrn9/oAIu0rI/pYxetEkl3MqoKfI/umyWUq4HkSZSw0xSMWycwFMPOWC5BnGqdpTD5DJJ1OaL2L" +
        "dW6dB28aaro="

    private const val REGIST_KEYS_1_PS5_B64 =
        "eU14MP4QUkyokFuafl/T4RPg8Q+j57tFf9yO1fEEXHhR7/hlWQM5hDeuWd8jtmA05kvi9UwTxtr5/bNlhNZF7CwA8u3cy5Nu" +
        "YUbl1gGU7niFDmhetVvN02NB/IFDHG98uui9hjHVcH+1SpA+hOFx4AKZ9HHnAu02r95WwpDgrsL5r1PG2GIWMif7bptIxur/" +
        "b3gCIpgsH7+wjqk5vN8X3tcO4XoBDsOH/Krkaw9bCvEYGYrlLDabQDCZJJRI10eyr2uMQJ5NbTQHwSYvuxT3vDZSvYT+Spr0" +
        "its0iarxDZQLkvQc5Gx5LW7AGQrVVZQUBRPCYiOz1CbERFZ6zRzq1HS5NkCfCPtJYgWSmK0dn4p2i9QPIUB2thaRRZNmzBLq" +
        "TfQJ4qwz0G9DUQc+15UsHh8MJLMOOu+V9et33SDyNZjyrqlm5hPvXTotZu3iHukySkC/N8ZwKdmMoWFKKT3HVZyUnskRRRAo" +
        "pyfR09CEecepsPavRYw81N879w2iTxOXeCfwSMClq4MBBdAS1x4SOk6Yd666sU61O1nKbaURgJGcB2lZWlNwfJWXEW1mjaO9" +
        "uy2wv5sQy8cPW35n4rBLuhASubyX/UjkisEPoTCdViAkGn1boLS+nThPtFaoTRN8ROiEl+t4LFKF5KL289lxnu64EUf7qRvH" +
        "QMbhGW1QoSo="

    private const val KEYS_A_PS5_B64 =
        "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"

    private const val KEYS_B_PS5_B64 =
        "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"
}
