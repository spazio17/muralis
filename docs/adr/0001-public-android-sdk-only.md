# 0001. Public Android SDK only

Muralis uses the public Android SDK and nothing else: no platform signature, no privileged permission, no system image
of its own. The strongest lock-down comes from Android's device owner role, given once on a new or reset device, and
without that role the app still runs and says what is missing. A system image can lock a device further, but only on the
one model it was built for; an ordinary app runs on almost any device from Android 8 on.
