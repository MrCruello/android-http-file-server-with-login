package fileserver

/** Runs the server on a computer, for working on the web page: args are port and home folder. */
fun main(args: Array<String>) {
    val server = FileServer(args[0].toInt(), listOf(User("alice", Passwords.hash("secret"), args[1])))
    server.start()
    println("http://localhost:${server.boundPort()}/  login: alice / secret  folder: ${args[1]}")
    Thread.currentThread().join()
}
