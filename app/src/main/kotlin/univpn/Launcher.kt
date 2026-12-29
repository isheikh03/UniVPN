@file:JvmName("UniVPN")

package univpn

/**
 * Entry point. The name matters: Java builds the X11 window class from it ("univpn-UniVPN"), and desktops
 * use that to find the installed menu entry univpn-UniVPN.desktop and show the right icon and grouping.
 */
fun main(arguments: Array<String>) = app.univpn.desktop.main(arguments)
