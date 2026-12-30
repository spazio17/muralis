# 0006. Plain HTTP pages are allowed

The manifest permits cleartext traffic for the whole app. The address of the page is typed in on the panel, many pages
on a local network have no HTTPS, and Android's network security configuration is fixed when the app is built, so it
cannot name an address chosen later. What Muralis itself serves is a separate matter: the web admin and the fleet always
use TLS.
