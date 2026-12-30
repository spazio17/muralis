# Glossary

The words Muralis uses, in the app, the web admin and the documents. One thing has one name everywhere. The code keeps
some older ones: the `Kiosk` prefix, `Screensaver` for Ambient, `Playlist` for an album, and `fleet` where people read
"All panels".

## The panel

**Panel**:
One device that runs Muralis. It has a name and an id of its own.
_Avoid_: kiosk, terminal, client, node

**Dashboard**:
What the panel is there to show: a web page, one app (see App lock) or cameras.
_Avoid_: home page, start page, URL

**App lock**:
The panel shows one chosen app in place of a web page, and opens it again when it closes. The settings call the choice
"App".
_Avoid_: single app mode, launcher

**Device owner**:
Android's role for the app that manages the whole device. It gives Muralis the full lock-down.
_Avoid_: admin mode, root

**Ordinary install**:
Muralis installed like any other app, without the device owner role. It runs with fewer protections.
_Avoid_: free version, limited mode

**Escape combination**:
One of the two recorded orders of corner taps: the first opens the settings, the second goes to the device's home
screen. One PIN can follow both. The settings keep them under "Way out".
_Avoid_: gesture, secret code, password

**Web admin**:
The panel's own settings in a browser, over HTTPS and behind a password.
_Avoid_: console, portal, backend

## The screen

**Ambient**:
What the panel shows while nobody uses it: the dimmed page, a black screen, another page or an album.
_Avoid_: screensaver, standby

**Display off**:
The dark panel. Either the device really sleeps, or a black film covers a screen that stays on.
_Avoid_: standby, power off

**Album**:
A named, ordered set of pictures from the Gallery that Ambient can show.
_Avoid_: playlist, slideshow

**Status light**:
The coloured frame drawn around the screen, set like a light.
_Avoid_: LED, border, frame

**Pop-up**:
A message, picture, camera or page shown over the dashboard for some seconds or until it is closed.
_Avoid_: toast, alert, notification

**Open once**:
Shows another page now without changing the stored dashboard.
_Avoid_: preview, temporary URL

## Commands, sensors and automations

**Command**:
One named action, such as `display.wake`, that means the same over HTTP and MQTT.
_Avoid_: request, RPC, service call

**Refusal**:
The answer to a command the panel does not carry out. It always gives the reason.
_Avoid_: error, failure

**Sensor**:
One value the panel knows about itself or its surroundings, or that an integration brings.
_Avoid_: entity, metric

**Automation**:
A rule that runs on the panel: When something happens, If the conditions hold, Then the actions in order.
_Avoid_: scene, script, workflow

**Integration**:
A part of the app that reads one kind of outside service and brings its values in as sensors.
_Avoid_: plugin, add-on, extension

**Network speaker**:
The panel as a speaker that other devices on the network can play sound on.
_Avoid_: cast, media player

## More than one panel

**Fleet**:
Panels that trust each other by their keys and share settings. People read "All panels".
_Avoid_: cluster, group, account

**Group**:
A named part of a fleet with shared settings of its own. A panel can be in several; the one higher in the list wins.
_Avoid_: label, tag, room

**Shared settings**:
The settings a fleet or a group holds for its panels.
_Avoid_: profile, policy, template

**Join code**:
Eight digits a panel shows so that another panel can add it. Used once, valid for ten minutes.
_Avoid_: pairing code, PIN, token

**Setup QR**:
The QR code that a new or reset device scans during Android's setup, to install Muralis as device owner.
_Avoid_: provisioning code, download link

**Invitation QR**:
A setup QR that also adds the new panel to the fleet.
_Avoid_: join link, enrolment token

**Muralis Pro**:
The one purchase that adds the fleet. Everything a single panel does is free without it.
_Avoid_: licence, subscription, premium
