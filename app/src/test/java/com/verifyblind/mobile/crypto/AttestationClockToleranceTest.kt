package com.verifyblind.mobile.crypto

import android.util.Base64
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.cert.CertPathBuilderException
import java.security.cert.CertificateFactory
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import java.time.Instant
import java.util.Date

/**
 * Telefon saati geri kaldığında yeni yenilenen Nitro leaf'i "henüz geçerli değil" görünür
 * (2026-12-22, VERIFYBLIND-IOS-4X). Tolerans yalnız bu yönde ve sınırlıdır.
 * Sertifikalar yapaydır; iOS `AttestationClockToleranceTests` aynılarını kullanır.
 * Leaf: 2026-01-01 12:00:00Z – 15:00:00Z.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AttestationClockToleranceTest {

    @Test
    fun `accepts a chain that is valid now`() = validate("2026-01-01T12:00:01Z")

    @Test
    fun `accepts a leaf that starts 67 seconds in the future`() = validate("2026-01-01T11:58:53Z")

    @Test
    fun `accepts a leaf at the edge of the tolerance`() = validate("2026-01-01T11:55:00Z")

    @Test
    fun `rejects a leaf beyond the tolerance`() = assertRejected("2026-01-01T11:54:59Z")

    @Test
    fun `rejects an expired leaf even by one second`() = assertRejected("2026-01-01T15:00:01Z")

    @Test
    fun `rejects an unknown root within the tolerance`() =
        assertRejected("2026-01-01T11:58:53Z", root = OTHER_ROOT)

    @Test
    fun `rejects a forged leaf signature within the tolerance`() =
        assertRejected("2026-01-01T11:58:53Z", leaf = FORGED_LEAF)

    @Test
    fun `rejects a missing intermediate within the tolerance`() =
        assertRejected("2026-01-01T11:58:53Z", intermediates = emptyList())

    private fun assertRejected(
        now: String,
        leaf: String = LEAF,
        intermediates: List<String> = listOf(INTERMEDIATE),
        root: String = ROOT
    ) {
        assertThrows(CertPathBuilderException::class.java) { validate(now, leaf, intermediates, root) }
    }

    private fun validate(
        now: String,
        leaf: String = LEAF,
        intermediates: List<String> = listOf(INTERMEDIATE),
        root: String = ROOT
    ) = AttestationVerifier.validateChain(
        cert(leaf), intermediates.map { cert(it) }, setOf(TrustAnchor(cert(root), null)),
        Date.from(Instant.parse(now))
    )

    private fun cert(base64: String): X509Certificate =
        CertificateFactory.getInstance("X.509")
            .generateCertificate(Base64.decode(base64, Base64.DEFAULT).inputStream()) as X509Certificate

    private companion object {
        const val ROOT = "MIIByzCCAVCgAwIBAgIUHSQSR2Ah2tmnEn4kzIh5LSsSJdMwCgYIKoZIzj0EAwMwFDESMBAGA1UEAwwJVGVzdCBSb290MB4XDTIwMDEwMTAwMDAwMFoXDTQ5MDEwMTAwMDAwMFowFDESMBAGA1UEAwwJVGVzdCBSb290MHYwEAYHKoZIzj0CAQYFK4EEACIDYgAEpaEkCdQdADAp+SzDMN12+IBVYI0RTjb/prw8evwmD2yMWO1OWKq+qppCj0k8XuKEXbtxDeztUnBFN15Oyh7n1WORzIgORN9vX8yH5UgYE1BWKJy6GAHdq1+J4JOSNxUto2MwYTAPBgNVHRMBAf8EBTADAQH/MA4GA1UdDwEB/wQEAwIBBjAdBgNVHQ4EFgQUqEbewwx+vQV2UHIduCUTlSeRxB4wHwYDVR0jBBgwFoAUqEbewwx+vQV2UHIduCUTlSeRxB4wCgYIKoZIzj0EAwMDaQAwZgIxAPtRIgklgYS8Cai7fg0jtagf4wr0bnLJarva60Zg/DhNt9gQL1+FG4Csvm+XNu845wIxANqbh1m6mnYUIiYn7+oH0f6vOSZ/OZLU8DlbyC/xPdUOSqijxPSOCmC/ySqo7uplVA=="
        const val OTHER_ROOT = "MIIBzDCCAVKgAwIBAgIUSt53x39uVpIicosUlofnq5tOZz0wCgYIKoZIzj0EAwMwFTETMBEGA1UEAwwKT3RoZXIgUm9vdDAeFw0yMDAxMDEwMDAwMDBaFw00OTAxMDEwMDAwMDBaMBUxEzARBgNVBAMMCk90aGVyIFJvb3QwdjAQBgcqhkjOPQIBBgUrgQQAIgNiAATVCNTdIZtwO1atp+8OfL4tAxjseqa3+cpqz77DmIbaMGftYqaTHBzt8YUwtDeuUY9RTXFKkTqPeLwM+x6Sjd1fUfLpMZy4PlMP+hEUpigkqwf6DsUQKIBH+LcygzYNRj2jYzBhMA8GA1UdEwEB/wQFMAMBAf8wDgYDVR0PAQH/BAQDAgEGMB0GA1UdDgQWBBSJ5H+qhJK+AH+MVM8QSj1kJVXc9jAfBgNVHSMEGDAWgBSJ5H+qhJK+AH+MVM8QSj1kJVXc9jAKBggqhkjOPQQDAwNoADBlAjBQ9om5WNgt/blMFmPxRONtKpmXeCuYUrj44CHBxSfNg3YRdqWfuazESlyy3jlt3zACMQC/HNehylUgB5OpgQhE2dHDMhks2ePqVpgQVTMAIZlcL0SCBEia1N/jGqWaNiGHLNA="
        const val INTERMEDIATE = "MIIB0zCCAVigAwIBAgIUDh2Mc7xzOA+30h+BzWpm1X1HQqwwCgYIKoZIzj0EAwMwFDESMBAGA1UEAwwJVGVzdCBSb290MB4XDTI1MTIyMDAwMDAwMFoXDTI2MDEyMDAwMDAwMFowHDEaMBgGA1UEAwwRVGVzdCBJbnRlcm1lZGlhdGUwdjAQBgcqhkjOPQIBBgUrgQQAIgNiAAQmtDz9Y9Y1gLpu7RUK90EvWOCfzq5mwzcILdxqz0hhpRMe7l8pyqQ5WRT/qJu41WR0JZ9rtN+WPnEUlQfjDVEQ3e5KyF1Lbq6rWd7GP/0MyMsaQXjWYW7mAfrSnezuF+CjYzBhMA8GA1UdEwEB/wQFMAMBAf8wDgYDVR0PAQH/BAQDAgEGMB0GA1UdDgQWBBQhvckNBZ+SO0tyg2+ozlXkC8yf9DAfBgNVHSMEGDAWgBSoRt7DDH69BXZQch24JROVJ5HEHjAKBggqhkjOPQQDAwNpADBmAjEAvqJalurUyH3xyqFbZBoXDRnGgLu5n2DVVpYP12yeRQFc+slKr7l1pXZV/KaQFAImAjEA/4Dl1hlL8lX1BXvWmGyiW/nktNqYWlkY4O35dltzGunYQOGdWpFDDRazNI7+1Sxf"
        const val LEAF = "MIIBzzCCAVWgAwIBAgIUdcb4mxT9NKETxZraNxPWbC9USK8wCgYIKoZIzj0EAwMwHDEaMBgGA1UEAwwRVGVzdCBJbnRlcm1lZGlhdGUwHhcNMjYwMTAxMTIwMDAwWhcNMjYwMTAxMTUwMDAwWjAUMRIwEAYDVQQDDAlUZXN0IExlYWYwdjAQBgcqhkjOPQIBBgUrgQQAIgNiAAQVUJUKoVEcCcz1dADiJ2qiVmqlQ3P+/lcwf2ZYcvgoFazz5Fn9W4wLf4j74HVvBqytStqcMAqAmauwlfou+USqydJ+HyPUzZVR8Fh1uHTZsmu6N5C+pyIrdoXAZNM9D4ejYDBeMAwGA1UdEwEB/wQCMAAwDgYDVR0PAQH/BAQDAgeAMB0GA1UdDgQWBBQ/bFn31l03nlffPXTuJpvElzzVTjAfBgNVHSMEGDAWgBQhvckNBZ+SO0tyg2+ozlXkC8yf9DAKBggqhkjOPQQDAwNoADBlAjBfJyQw4cXGBrQ7RpgXbh5AdQsAUCXLa1hUDArCqEKVJRiCmp2baBkp25GZ1Pvej2sCMQDEdECLArNk2wS7WTYMB7l2mGxpbiUa8ydPUfGZq7+DyI9t/DHc7NnfERCqFcA3UL8="
        const val FORGED_LEAF = "MIIBoDCCASagAwIBAgIUeGb9+VaTDf5exdUsoRuYL3xEO24wCgYIKoZIzj0EAwMwHDEaMBgGA1UEAwwRVGVzdCBJbnRlcm1lZGlhdGUwHhcNMjYwMTAxMTIwMDAwWhcNMjYwMTAxMTUwMDAwWjAUMRIwEAYDVQQDDAlUZXN0IExlYWYwdjAQBgcqhkjOPQIBBgUrgQQAIgNiAAQVUJUKoVEcCcz1dADiJ2qiVmqlQ3P+/lcwf2ZYcvgoFazz5Fn9W4wLf4j74HVvBqytStqcMAqAmauwlfou+USqydJ+HyPUzZVR8Fh1uHTZsmu6N5C+pyIrdoXAZNM9D4ejMTAvMAwGA1UdEwEB/wQCMAAwHwYDVR0jBBgwFoAUIb3JDQWfkjtLcoNvqM5V5AvMn/QwCgYIKoZIzj0EAwMDaAAwZQIxAKDwBgvxLN6l0tzTRDNCN0F6iSx8hjoGrvoSRrpDxF329AS79hbNqVzPI2IGx5dokQIwKowL8Cw1o2liU9dO0NSLpukeV6Nr8Ip+ltjVbNcnFZFx/4eqWFb26gvSpHyTSKfM"
    }
}
