# 0007. Screens are built in Java with framework views

The panel's screens are written in Java with Android's own views, without Kotlin, Compose or the AndroidX interface
libraries. Muralis runs unattended for months on old and small devices, and every library brings start-up code,
exported components and updates that nobody asked for. The price is more code written by hand; a new dependency needs a
reason in `app/build.gradle`.
