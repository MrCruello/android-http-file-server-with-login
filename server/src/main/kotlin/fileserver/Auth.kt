package fileserver

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** An account. [root] is the absolute path of the only folder this user can see. */
data class User(val name: String, val passwordHash: String, val root: String)

object Passwords {
    private const val ITERATIONS = 120_000
    private const val KEY_BITS = 256
    private val random = SecureRandom()

    fun hash(password: String): String {
        val salt = ByteArray(16).also(random::nextBytes)
        val b64 = Base64.getEncoder().withoutPadding()
        return "pbkdf2$$ITERATIONS$${b64.encodeToString(salt)}$${b64.encodeToString(derive(password, salt, ITERATIONS))}"
    }

    fun verify(password: String, stored: String): Boolean {
        val parts = stored.split('$')
        if (parts.size != 4 || parts[0] != "pbkdf2") return false
        val salt = Base64.getDecoder().decode(parts[2])
        val expected = Base64.getDecoder().decode(parts[3])
        return MessageDigest.isEqual(expected, derive(password, salt, parts[1].toInt()))
    }

    private fun derive(password: String, salt: ByteArray, iterations: Int): ByteArray =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(password.toCharArray(), salt, iterations, KEY_BITS))
            .encoded
}

/** Checks passwords, slows down guessing, and keeps browser sessions (in memory only). */
class Auth(users: List<User>, private val now: () -> Long = System::currentTimeMillis) {
    private class Session(val user: User, @Volatile var expires: Long)
    private class Failures(var count: Int, var blockedUntil: Long, var last: Long)

    private val random = SecureRandom()
    private val sessions = ConcurrentHashMap<String, Session>()
    private val failures = HashMap<String, Failures>()

    // WebDAV clients send the password with every request and PBKDF2 is slow on purpose, so
    // remember credentials that already passed, as salted digests.
    private val verified = ConcurrentHashMap<String, User>()
    private val cacheSalt = ByteArray(32).also(random::nextBytes)

    // Unknown names take as long to reject as wrong passwords.
    private val dummyHash = Passwords.hash("unused")

    @Volatile
    private var users: Map<String, User> = users.associateBy { it.name }

    /** Applies account changes; anyone whose account changed or vanished is signed out. */
    @Synchronized
    fun setUsers(list: List<User>) {
        users = list.associateBy { it.name }
        verified.clear()
        sessions.values.removeIf { users[it.user.name] != it.user }
    }

    /** Returns the user, or null if the credentials are wrong. Throws 429 while [address] is blocked. */
    fun check(name: String, password: String, address: String): User? {
        val key = digest(name, password)
        verified[key]?.let { return it }
        return checkSlow(name, password, address, key)
    }

    // Synchronized, so parallel guesses cannot all slip in before the first failure is counted.
    @Synchronized
    private fun checkSlow(name: String, password: String, address: String, key: String): User? {
        val time = now()
        failures.values.removeIf { time - it.last > FORGET_FAILURES_MS }
        failures[address]?.let {
            val wait = it.blockedUntil - time
            if (wait > 0) throw HttpError(429, "Too many failed logins. Try again in ${wait / 1000 + 1} s.")
        }
        val user = users[name]
        val ok = Passwords.verify(password, user?.passwordHash ?: dummyHash)
        if (user != null && ok) {
            failures.remove(address)
            verified[key] = user
            return user
        }
        val f = failures.getOrPut(address) { Failures(0, 0, 0) }
        f.count++
        f.last = time
        if (f.count >= FREE_ATTEMPTS) {
            f.blockedUntil = time + minOf(MAX_BLOCK_MS, 2_000L shl minOf(f.count - FREE_ATTEMPTS, 10))
        }
        return null
    }

    @Synchronized
    fun openSession(user: User): String {
        val time = now()
        sessions.values.removeIf { it.expires < time }
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
        // The account may have been edited while its password was being checked.
        if (users[user.name] != user) throw HttpError(401, "Wrong username or password.")
        sessions[token] = Session(user, time + SESSION_MS)
        return token
    }

    fun session(token: String?): User? {
        val s = sessions[token ?: return null] ?: return null
        val time = now()
        if (s.expires < time) {
            sessions.remove(token)
            return null
        }
        s.expires = time + SESSION_MS
        return s.user
    }

    fun closeSession(token: String?) {
        if (token != null) sessions.remove(token)
    }

    private fun digest(name: String, password: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(cacheSalt)
        md.update(name.toByteArray())
        md.update(0)
        md.update(password.toByteArray())
        return Base64.getEncoder().encodeToString(md.digest())
    }

    private companion object {
        const val FREE_ATTEMPTS = 5
        const val MAX_BLOCK_MS = 5 * 60_000L
        const val FORGET_FAILURES_MS = 15 * 60_000L
        const val SESSION_MS = 7 * 24 * 3600_000L
    }
}
