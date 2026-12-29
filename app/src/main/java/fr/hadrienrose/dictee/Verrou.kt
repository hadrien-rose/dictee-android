package fr.hadrienrose.dictee

import android.annotation.TargetApi
import android.app.Activity
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * Le verrou de Prisme : la page donne un défi, le téléphone demande l'empreinte, le visage ou son code, puis signe avec une
 * clé qui ne sort jamais de lui (docs/VERROU.md de Prisme). Le même fichier dans les trois apps, au nom près. Sans vérification
 * de la personne, la clé ne signe rien ; la page garde toujours le mot de passe en secours.
 */
object Verrou {
    const val APPLI = "dictee"
    private const val CLE = "prisme-verrou"
    private val DEFI_RE = Regex("^[A-Za-z0-9_-]{16,200}$")
    private var enCours: CancellationSignal? = null

    fun defiOk(defi: String?): Boolean = defi != null && DEFI_RE.matches(defi)
    fun texte(defi: String): String = "prisme-verrou|$APPLI|$defi"

    /** Sur le fil principal. `repondre` reçoit, une seule fois, le JSON attendu par `window.verrouSigne`. */
    fun signer(act: Activity, defi: String?, repondre: (String) -> Unit) {
        fun erreur(dit: String) = repondre(JSONObject().put("erreur", dit).toString())
        if (!defiOk(defi)) return erreur("Demande illisible : réessayez")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return erreur("Ce téléphone est trop ancien : utilisez le mot de passe")
        try {
            demander(act, defi!!, repondre, ::erreur)
        } catch (_: Exception) {
            erreur("Le téléphone n'a pas pu signer : vérifiez son verrouillage, ou utilisez le mot de passe")
        }
    }

    @TargetApi(Build.VERSION_CODES.R)
    private fun demander(act: Activity, defi: String, repondre: (String) -> Unit, erreur: (String) -> Unit) {
        val sig = signature()
        val avant = enCours
        val arret = CancellationSignal()
        enCours = arret
        avant?.cancel()
        BiometricPrompt.Builder(act).setTitle("Ouvrir Prisme")
            .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL).build()
            .authenticate(BiometricPrompt.CryptoObject(sig), arret, act.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    try { repondre(reponse(sig, defi)) } catch (_: Exception) { erreur("Le téléphone n'a pas pu signer : réessayez") }
                }
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (enCours === arret) erreur(errString.toString().ifBlank { "Annulé" })   // remplacée par une autre demande, elle se tait
                }
            })
    }

    private fun magasin(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    @TargetApi(Build.VERSION_CODES.R)
    private fun creer() {
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
            initialize(KeyGenParameterSpec.Builder(CLE, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)   // une personne, une signature
                .build())
        }.generateKeyPair()
    }

    /** La signature prête à servir, une fois la personne vérifiée ; une clé perdue par le téléphone se refait. */
    @TargetApi(Build.VERSION_CODES.R)
    private fun signature(): Signature {
        if (!magasin().containsAlias(CLE)) creer()
        fun prete() = Signature.getInstance("SHA256withECDSA").apply { initSign(magasin().getKey(CLE, null) as PrivateKey) }
        return try { prete() } catch (_: KeyPermanentlyInvalidatedException) { magasin().deleteEntry(CLE); creer(); prete() }
    }

    private fun b64(o: ByteArray): String = Base64.encodeToString(o, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

    private fun reponse(sig: Signature, defi: String): String {
        val publique = magasin().getCertificate(CLE).publicKey.encoded
        sig.update(texte(defi).toByteArray(Charsets.UTF_8))
        return JSONObject().put("id", b64(MessageDigest.getInstance("SHA-256").digest(publique))).put("appli", APPLI).put("defi", defi)
            .put("signature", b64(sig.sign())).put("publique", b64(publique)).toString()
    }

    /** L'appel à la page, la réponse passée en texte. */
    fun js(json: String): String = "window.verrouSigne&&verrouSigne(" + JSONObject.quote(json) + ")"
}
