package fileserver

/** Runs the server on a computer, for working on the web page: args are port, home folder and maybe a reverse proxy's address. */
fun main(args: Array<String>) {
    val limit = args.getOrNull(2)?.let { ClientLimit.Proxy(it) } ?: ClientLimit.None
    val server = FileServer(args[0].toInt(), listOf(User("alice", Passwords.hash("secret"), args[1])), limit = limit)
    server.start()
    println("http://localhost:${server.boundPort()}/  login: alice / secret  folder: ${args[1]}")
    Thread.currentThread().join()
}
