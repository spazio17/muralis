# 0003. Panels trust each other's keys

Each panel makes its own key, and the panels of a fleet talk over mutual TLS and act only for the keys in the fleet's
signed list; certificate names, dates and chains are not checked. A key outside the list reaches only the few routes for
joining, while a code or an invitation is open, and a removed one is only told so. A certificate authority or one password for
the whole fleet would be simpler to explain, but losing it would lose every panel. With separate keys, removing one
panel revokes that panel's key alone, and it comes back only by joining again.
