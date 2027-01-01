"use strict";

// The page half of the app. window.Android is the Bridge in MainActivity.java,
// and MainActivity calls the functions on window.app at the end of this file.

const CATEGORIES = [
    "Waypoint", "Fuel", "Camp", "Pit", "Hazard", "Obstacle", "Favorite"
];
const START = [33.4325, -111.6084];
const LONG_PRESS_MS = 550;
const LONG_PRESS_MOVE_PX = 14;
const FIX_STALE_MS = 5000;
const MOVING_MPS = 1;
const TAB_VIEWS = ["list", "trips", "media", "setup"];
const PLAY_ICON = "M7 4v16l13-8Z";
const PAUSE_ICON = "M6 4h4.5v16H6ZM13.5 4H18v16h-4.5Z";

const $ = id => document.getElementById(id);

const unit = Math.min(
    Math.max(window.innerHeight, screen.height) / 100,
    Math.max(window.innerWidth, screen.width) / 250
);
document.documentElement.style.setProperty("--u", unit + "px");

const state = {
    gps: { state: "on", satellitesUsed: 0, satellitesSeen: 0 },
    fix: null,
    fixTime: 0,
    bearing: null,
    waypoints: [],
    selectedId: "",
    targetId: localStorage.getItem("targetId") || "",
    sort: localStorage.getItem("sort") || "distance",
    follow: true,
    view: "list",
    edit: null,
    trips: [],
    tripId: "",
    trip: { recording: false },
    shownTrips: new Set(JSON.parse(localStorage.getItem("shownTrips") || "[]")),
    media: { access: false, playing: false, package: "", art: 0 },
    musicApps: []
};

// ---- Helpers ----

function fixIsFresh() {
    return !!state.fix && Date.now() - state.fixTime < FIX_STALE_MS;
}

function metersTo(waypoint) {
    return state.fix
        ? map.distance(
            [state.fix.latitude, state.fix.longitude],
            [waypoint.latitude, waypoint.longitude])
        : null;
}

function distanceText(meters) {
    if (meters === null) {
        return "--";
    }
    const miles = meters / 1609.34;
    if (miles < 0.1) {
        return Math.round(meters * 3.28084) + " ft";
    }
    return miles.toFixed(miles < 100 ? 1 : 0) + " mi";
}

function bearingTo(waypoint) {
    const rad = Math.PI / 180;
    const lat1 = state.fix.latitude * rad;
    const lat2 = waypoint.latitude * rad;
    const deltaLon = (waypoint.longitude - state.fix.longitude) * rad;
    const y = Math.sin(deltaLon) * Math.cos(lat2);
    const x = Math.cos(lat1) * Math.sin(lat2)
        - Math.sin(lat1) * Math.cos(lat2) * Math.cos(deltaLon);
    return (Math.atan2(y, x) / rad + 360) % 360;
}

function compass(degrees) {
    return ["N", "NE", "E", "SE", "S", "SW", "W", "NW"][Math.round(degrees / 45) % 8];
}

function coordinatesText(point) {
    return point.latitude.toFixed(5) + ", " + point.longitude.toFixed(5);
}

function byId(id) {
    return state.waypoints.find(waypoint => waypoint.id === id) || null;
}

let messageTimer = 0;

function showMessage(text, stay) {
    clearTimeout(messageTimer);
    $("message").textContent = text;
    $("message").hidden = !text;
    if (text && !stay) {
        messageTimer = setTimeout(() => { $("message").hidden = true; }, 6000);
    }
}

// ---- Map ----

const map = L.map("map", {
    zoomControl: false,
    doubleClickZoom: false,
    minZoom: 2,
    maxZoom: 19
}).setView(START, 11);
map.attributionControl.setPrefix(false);

let tiles = null;

function loadMap() {
    const info = JSON.parse(Android.mapInfo());
    const loaded = info.version !== undefined;
    if (tiles) {
        map.removeLayer(tiles);
        tiles = null;
    }
    $("no-map").hidden = loaded;
    $("map-details").textContent = loaded
        ? (info.name || "Map") + ", " + (info.sizeBytes / 1e6).toFixed(0)
            + " MB, zoom " + info.minZoom + " to " + info.maxZoom
        : "Needs a raster .mbtiles file, for example the Pi's maps/active.mbtiles.";
    if (!loaded) {
        return;
    }
    // Past the map's own zoom range, Leaflet stretches the nearest level it has.
    tiles = L.tileLayer("/tiles/{z}/{x}/{y}?v=" + info.version, {
        minZoom: 2,
        maxZoom: 19,
        minNativeZoom: info.minZoom,
        maxNativeZoom: info.maxZoom,
        attribution: textOnly(info.attribution)
    }).addTo(map);

    const box = (info.bounds || "").split(",").map(Number);
    if (box.length === 4 && box.every(Number.isFinite)) {
        const bounds = L.latLngBounds([box[1], box[0]], [box[3], box[2]]);
        const here = state.fix && [state.fix.latitude, state.fix.longitude];
        if (!here) {
            // Keep following on, so the first GPS fix takes over from here.
            map.fitBounds(bounds, { animate: false });
        } else if (!bounds.contains(here)) {
            setFollow(false);
            map.fitBounds(bounds, { animate: false });
        }
    }
}

// Map files may carry HTML in their credit line. Show only its words.
function textOnly(html) {
    const words = new DOMParser().parseFromString(html || "", "text/html").body.textContent;
    const holder = document.createElement("span");
    holder.textContent = words;
    return holder.innerHTML;
}

function setFollow(on) {
    state.follow = on;
    $("follow").classList.toggle("on", on);
    $("follow").textContent = on ? "FOLLOWING" : "FOLLOW ME";
    if (on && state.fix) {
        map.setView([state.fix.latitude, state.fix.longitude], map.getZoom());
    }
}

const vehicle = L.marker(START, {
    interactive: false,
    zIndexOffset: 1000,
    icon: L.divIcon({
        className: "",
        html: '<svg class="vehicle" viewBox="0 0 24 24"><path d="M12 2 20 21 12 16.5 4 21Z"/></svg>',
        iconSize: [7 * unit, 7 * unit]
    })
});

const targetLine = L.polyline([], {
    color: "#2da8ff", weight: 5, dashArray: "4 12", interactive: false
}).addTo(map);

function pin(kind) {
    const size = 9 * unit;
    return L.divIcon({
        className: "",
        html: '<div class="pin-touch ' + kind + '"><div class="pin"></div></div>',
        iconSize: [size, size]
    });
}

// Long trips have thousands of points, which draw faster on a canvas.
const canvas = L.canvas({ padding: 0.5 });
const tripLines = {};
const currentLine = L.polyline([], {
    renderer: canvas, color: "#ff5d5d", weight: 5, interactive: false
}).addTo(map);

const pins = L.layerGroup().addTo(map);
const newPin = L.marker(START, { interactive: false, zIndexOffset: 2000, icon: pin("new") });

function drawPins() {
    pins.clearLayers();
    for (const waypoint of state.waypoints) {
        const selected = waypoint.id === state.selectedId;
        const hazard = /^(hazard|obstacle)$/i.test(waypoint.category);
        L.marker([waypoint.latitude, waypoint.longitude], {
            icon: pin((selected ? "selected " : "") + (hazard ? "hazard" : "")),
            zIndexOffset: selected ? 800 : 0
        }).on("click", () => {
            if (state.view !== "edit") {
                openInfo(waypoint.id, false);
            }
        }).addTo(pins);
    }
}

// Long press places a waypoint. A second finger or a drag cancels it.
(function watchLongPress() {
    const area = $("map");
    const fingers = new Set();
    let timer = 0;
    let start = null;

    const cancel = () => clearTimeout(timer);

    area.addEventListener("pointerdown", event => {
        fingers.add(event.pointerId);
        cancel();
        if (fingers.size > 1 || state.view === "edit"
                || event.target.closest(".leaflet-marker-icon")) {
            return;
        }
        start = { x: event.clientX, y: event.clientY };
        timer = setTimeout(() => {
            const place = map.mouseEventToLatLng({ clientX: start.x, clientY: start.y }).wrap();
            openEditor(null, { latitude: place.lat, longitude: place.lng });
        }, LONG_PRESS_MS);
    });
    area.addEventListener("pointermove", event => {
        if (start && Math.hypot(event.clientX - start.x, event.clientY - start.y)
                > LONG_PRESS_MOVE_PX) {
            cancel();
        }
    });
    for (const type of ["pointerup", "pointercancel"]) {
        window.addEventListener(type, event => {
            fingers.delete(event.pointerId);
            cancel();
        });
    }
    area.addEventListener("contextmenu", event => event.preventDefault());
})();

map.on("dragstart", () => setFollow(false));

// ---- Driving panel ----

function gpsStatus() {
    const gps = state.gps;
    if (gps.state === "missing") {
        return ["bad", "No GPS on this unit"];
    }
    if (gps.state === "denied") {
        return ["bad", "GPS not allowed. Tap to allow"];
    }
    if (gps.state === "off") {
        return ["bad", "Location is turned off"];
    }
    if (fixIsFresh()) {
        return ["good", "GPS, " + gps.satellitesUsed + " satellites"];
    }
    return ["", (state.fix ? "GPS lost, " : "Searching, ")
        + gps.satellitesSeen + " satellites seen"];
}

function drawDriving() {
    const fresh = fixIsFresh();
    const [kind, text] = gpsStatus();
    $("gps").className = kind;
    $("gps-text").textContent = text;

    $("speed").textContent = fresh ? Math.round(state.fix.speed * 2.23694) : "--";
    const known = fresh && state.bearing !== null;
    $("heading").textContent = known ? compass(state.bearing) : "--";
    $("degrees").textContent = known ? Math.round(state.bearing) % 360 + "\u00b0" : "";
    $("mark-here").disabled = !fresh;

    if (state.fix) {
        vehicle.setLatLng([state.fix.latitude, state.fix.longitude]).addTo(map);
        const arrow = vehicle.getElement().firstChild;
        arrow.classList.toggle("stale", !fresh);
        arrow.style.transform = "rotate(" + (state.bearing || 0) + "deg)";
    }

    const target = byId(state.targetId);
    $("target").hidden = !target;
    targetLine.setLatLngs(target && state.fix
        ? [[state.fix.latitude, state.fix.longitude], [target.latitude, target.longitude]]
        : []);
    if (target) {
        $("target-name").textContent = target.name;
        $("target-distance").textContent = distanceText(fresh ? metersTo(target) : null);
        // The arrow points the way to turn, so it needs a heading as well as a fix.
        $("target-arrow").style.visibility = known ? "visible" : "hidden";
        if (known) {
            $("target-arrow").style.transform =
                "rotate(" + (bearingTo(target) - state.bearing) + "deg)";
        }
    }
}

function setTarget(id) {
    state.targetId = id;
    localStorage.setItem("targetId", id);
    drawDriving();
}

// ---- Right panel ----

function show(view) {
    state.view = view;
    for (const name of ["list", "edit", "info", "trips", "trip", "media", "phone", "check", "setup"]) {
        $("view-" + name).hidden = name !== view;
    }
    $("tabs").hidden = !TAB_VIEWS.includes(view);
    for (const button of document.querySelectorAll("#tabs button")) {
        button.classList.toggle("on", button.dataset.view === view);
    }
    if (view !== "trip" && state.tripId) {
        state.tripId = "";
        drawTripLines();
    }
    if (view !== "edit") {
        newPin.remove();
    }
    if (view !== "info" && view !== "edit" && state.selectedId) {
        state.selectedId = "";
        drawPins();
    }
    if (view === "list") {
        drawList();
    } else if (view === "trips") {
        drawTrips();
    } else if (view === "media") {
        state.musicApps = JSON.parse(Android.musicApps());
        drawMedia();
        drawVolume(0);
    } else if (view === "check") {
        fillFacts($("check-facts"), JSON.parse(Android.musicCheck()));
    }
    if (document.activeElement) {
        document.activeElement.blur();
    }
}

function drawList() {
    $("sort").textContent = state.sort === "name" ? "BY NAME" : "NEAREST";
    const sorted = state.waypoints.slice().sort((a, b) =>
        state.sort === "distance" && state.fix
            ? metersTo(a) - metersTo(b)
            : a.name.localeCompare(b.name, undefined, { numeric: true }));

    const list = $("list");
    const scroll = list.scrollTop;
    list.textContent = "";
    if (!sorted.length) {
        const empty = document.createElement("p");
        empty.className = "hint";
        empty.textContent = "No waypoints yet. Press and hold the map to add one.";
        list.append(empty);
    }
    for (const waypoint of sorted) {
        const item = document.createElement("button");
        const words = document.createElement("div");
        const name = document.createElement("strong");
        const category = document.createElement("small");
        const distance = document.createElement("span");
        item.className = "item";
        name.textContent = waypoint.name;
        category.textContent = waypoint.category;
        distance.dataset.id = waypoint.id;
        distance.textContent = distanceText(metersTo(waypoint));
        words.append(name, category);
        item.append(words, distance);
        item.onclick = () => openInfo(waypoint.id, true);
        list.append(item);
    }
    list.scrollTop = scroll;
}

// Updates the numbers only, so the list never reorders under a finger.
function drawDistances() {
    if (state.view === "list") {
        for (const span of document.querySelectorAll("#list span")) {
            const waypoint = byId(span.dataset.id);
            if (waypoint) {
                span.textContent = distanceText(metersTo(waypoint));
            }
        }
    } else if (state.view === "info") {
        const waypoint = byId(state.selectedId);
        if (waypoint) {
            $("info-distance").textContent = distanceText(metersTo(waypoint));
        }
    }
}

function openInfo(id, center) {
    const waypoint = byId(id);
    if (!waypoint) {
        show("list");
        return;
    }
    state.selectedId = id;
    drawPins();
    $("info-name").textContent = waypoint.name;
    $("info-category").textContent = waypoint.category;
    $("info-coordinates").textContent = coordinatesText(waypoint);
    $("info-notes").textContent = waypoint.notes || "";
    resetDelete();
    show("info");
    drawDistances();
    if (center) {
        setFollow(false);
        map.setView([waypoint.latitude, waypoint.longitude], Math.max(map.getZoom(), 14));
    }
}

function nextName() {
    let number = state.waypoints.length + 1;
    while (state.waypoints.some(waypoint => waypoint.name === "Waypoint " + number)) {
        number++;
    }
    return "Waypoint " + number;
}

// Pass a waypoint to change it, or null and a place to make a new one.
function openEditor(waypoint, place) {
    state.edit = {
        id: waypoint ? waypoint.id : "",
        latitude: (waypoint || place).latitude,
        longitude: (waypoint || place).longitude,
        category: waypoint ? waypoint.category : CATEGORIES[0]
    };
    $("edit-title").textContent = waypoint ? "EDIT" : "NEW";
    $("edit-coordinates").textContent = coordinatesText(state.edit);
    $("edit-name").value = waypoint ? waypoint.name : nextName();
    $("edit-notes").value = waypoint ? waypoint.notes || "" : "";
    show("edit");
    drawCategories();
    if (!waypoint) {
        setFollow(false);
        newPin.setLatLng([place.latitude, place.longitude]).addTo(map);
    }
}

function drawCategories() {
    const names = CATEGORIES.slice();
    const same = names.find(name => name.toLowerCase() === state.edit.category.toLowerCase());
    if (same) {
        state.edit.category = same;
    } else {
        names.push(state.edit.category);
    }
    $("edit-categories").textContent = "";
    for (const name of names) {
        const button = document.createElement("button");
        button.textContent = name;
        button.classList.toggle("on", name === state.edit.category);
        button.onclick = () => {
            state.edit.category = name;
            drawCategories();
        };
        $("edit-categories").append(button);
    }
}

function saveEditor() {
    const edit = state.edit;
    const name = $("edit-name").value;
    const notes = $("edit-notes").value;
    const result = JSON.parse(edit.id
        ? Android.updateWaypoint(edit.id, name, edit.category, notes)
        : Android.createWaypoint(name, edit.category, notes, edit.latitude, edit.longitude));
    if (result.error) {
        showMessage(result.error);
        return;
    }
    loadWaypoints();
    if (edit.id) {
        openInfo(edit.id, false);
    } else {
        show("list");
        showMessage("Saved " + name.trim() + ".");
    }
}

function closeEditor() {
    if (state.edit.id) {
        openInfo(state.edit.id, false);
    } else {
        show("list");
    }
}

let deleteTimer = 0;

function resetDelete() {
    clearTimeout(deleteTimer);
    for (const button of [$("info-delete"), $("trip-delete")]) {
        button.classList.remove("confirm");
        button.textContent = "DELETE";
    }
}

// The first tap asks. Returns true on the second.
function confirmDelete(button) {
    if (button.classList.contains("confirm")) {
        return true;
    }
    button.classList.add("confirm");
    button.textContent = "TAP TO DELETE";
    deleteTimer = setTimeout(resetDelete, 4000);
    return false;
}

function pressDelete() {
    if (!confirmDelete($("info-delete"))) {
        return;
    }
    const id = state.selectedId;
    const result = JSON.parse(Android.deleteWaypoint(id));
    resetDelete();
    if (result.error) {
        showMessage(result.error);
        return;
    }
    if (state.targetId === id) {
        setTarget("");
    }
    loadWaypoints();
    show("list");
}

function loadWaypoints() {
    state.waypoints = JSON.parse(Android.waypoints()).map(waypoint =>
        Object.assign({}, waypoint, {
            name: String(waypoint.name),
            category: String(waypoint.category || CATEGORIES[0]),
            latitude: Number(waypoint.latitude),
            longitude: Number(waypoint.longitude)
        }));
    drawPins();
    drawDriving();
    if (state.view === "list") {
        drawList();
    }
}

function openSetup() {
    const system = JSON.parse(Android.systemInfo());
    fillFacts($("system"), Object.entries(system));
    show("setup");
}

// ---- Trips ----

function durationText(seconds) {
    const minutes = Math.round(seconds / 60);
    return minutes < 60
        ? minutes + " min"
        : Math.floor(minutes / 60) + " h " + minutes % 60 + " min";
}

function tripDate(trip) {
    const date = new Date(trip.started);
    return isNaN(date) ? trip.name : date.toLocaleString("en-US", {
        weekday: "short", month: "short", day: "numeric", hour: "numeric", minute: "2-digit"
    });
}

function loadTrips() {
    state.trips = JSON.parse(Android.trips());
    state.trip = JSON.parse(Android.currentTrip());
    currentLine.setLatLngs(state.trip.points);
    drawTripLines();
    if (state.view === "trips") {
        drawTrips();
    }
}

function drawCurrentTrip() {
    const trip = state.trip;
    $("trip-now").classList.toggle("on", trip.recording);
    $("trip-now-text").textContent = trip.recording
        ? "Recording, " + distanceText(trip.distanceMeters)
        : "Records by itself when you drive";
}

function drawTrips() {
    drawCurrentTrip();
    const list = $("trip-list");
    const scroll = list.scrollTop;
    list.textContent = "";
    if (!state.trips.length) {
        const empty = document.createElement("p");
        empty.className = "hint";
        empty.textContent = "No saved trips yet. A trip is saved after you have been "
            + "stopped for 5 minutes.";
        list.append(empty);
    }
    for (const trip of state.trips) {
        const item = document.createElement("button");
        const words = document.createElement("div");
        const name = document.createElement("strong");
        const details = document.createElement("small");
        const distance = document.createElement("span");
        item.className = "item";
        name.textContent = tripDate(trip);
        details.textContent = durationText(trip.durationSeconds)
            + (state.shownTrips.has(trip.id) ? ", on map" : "");
        distance.textContent = distanceText(trip.distanceMeters);
        words.append(name, details);
        item.append(words, distance);
        item.onclick = () => openTrip(trip);
        list.append(item);
    }
    list.scrollTop = scroll;
}

// Draws the open trip and the ones kept on the map.
function drawTripLines() {
    for (const trip of state.trips) {
        const open = trip.id === state.tripId;
        const line = tripLines[trip.id];
        if (!open && !state.shownTrips.has(trip.id)) {
            if (line) {
                line.remove();
                delete tripLines[trip.id];
            }
            continue;
        }
        const style = { color: open ? "#2da8ff" : "#c58bff", weight: open ? 7 : 4 };
        if (line) {
            line.setStyle(style);
        } else {
            tripLines[trip.id] = L.polyline(JSON.parse(Android.tripPoints(trip.id)),
                Object.assign({ renderer: canvas, interactive: false }, style)).addTo(map);
        }
    }
}

function openTrip(trip) {
    state.tripId = trip.id;
    $("trip-name").textContent = tripDate(trip);
    const facts = [
        ["Distance", distanceText(trip.distanceMeters)],
        ["Time", durationText(trip.durationSeconds)],
        ["Top speed", Math.round(trip.topSpeedMps * 2.23694) + " mph"]
    ];
    fillFacts($("trip-facts"), facts);
    drawKeep();
    resetDelete();
    show("trip");
    drawTripLines();
    const bounds = tripLines[trip.id].getBounds();
    if (bounds.isValid()) {
        setFollow(false);
        map.fitBounds(bounds, { padding: [8 * unit, 8 * unit], maxZoom: 16 });
    }
}

function drawKeep() {
    const kept = state.shownTrips.has(state.tripId);
    $("trip-keep").textContent = kept ? "KEPT ON MAP" : "KEEP ON MAP";
    $("trip-keep").classList.toggle("on", kept);
}

function saveShownTrips() {
    localStorage.setItem("shownTrips", JSON.stringify([...state.shownTrips]));
}

function pressDeleteTrip() {
    if (!confirmDelete($("trip-delete"))) {
        return;
    }
    const id = state.tripId;
    resetDelete();
    if (!Android.deleteTrip(id)) {
        showMessage("Could not delete that trip.");
        return;
    }
    if (tripLines[id]) {
        tripLines[id].remove();
        delete tripLines[id];
    }
    state.shownTrips.delete(id);
    saveShownTrips();
    loadTrips();
    show("trips");
}

function fillFacts(list, facts) {
    list.textContent = "";
    for (const [name, text] of facts) {
        const term = document.createElement("dt");
        const value = document.createElement("dd");
        term.textContent = name;
        value.textContent = text;
        list.append(term, value);
    }
}

// ---- Media ----

function drawMedia() {
    const media = state.media;
    const song = media.package !== "";
    $("media-access").hidden = media.access;
    $("media-song").hidden = !media.access;
    $("media-title").textContent = song ? media.title || media.app : "Nothing playing";
    $("media-artist").textContent = song
        ? media.artist || (media.title ? media.app : "")
        : "Start music in one of the apps below.";
    $("media-album").textContent = song ? media.album : "";
    $("media-image").hidden = !media.art;
    if (media.art) {
        $("media-image").src = "/art/" + media.art;
    }
    $("media-toggle").querySelector("path").setAttribute(
        "d", media.playing ? PAUSE_ICON : PLAY_ICON);

    const apps = state.musicApps.slice();
    if (song && !apps.some(app => app.package === media.package)) {
        apps.unshift({ name: media.app, package: media.package });
    }
    $("phone-change").hidden = !localStorage.getItem("phoneScreen");
    $("media-apps").hidden = !media.access;
    $("media-apps").textContent = "";
    for (const app of apps) {
        const button = document.createElement("button");
        button.textContent = app.name;
        button.classList.toggle("on", app.package === media.package);
        button.onclick = () => Android.openApp(app.package);
        $("media-apps").append(button);
    }
}

// Android lets only the unit's own software connect a phone for music, so the
// most this app can do is open that software.
function openPhone(screen) {
    if (screen === "settings") {
        Android.openBluetoothSettings();
    } else {
        Android.openScreen(screen);
    }
}

function choosePhone() {
    const screens = JSON.parse(Android.screens());
    const likely = screens.filter(entry => entry.phone);
    const others = screens.filter(entry => !entry.phone);
    const list = $("phone-list");
    list.textContent = "";
    for (const entry of [
        ...likely,
        { name: "Android Bluetooth settings", screen: "settings" },
        ...others
    ]) {
        const button = document.createElement("button");
        const name = document.createElement("strong");
        button.className = "item";
        name.textContent = entry.name;
        button.classList.toggle("on", entry.screen === localStorage.getItem("phoneScreen"));
        button.append(name);
        button.onclick = () => {
            localStorage.setItem("phoneScreen", entry.screen);
            show("media");
            openPhone(entry.screen);
        };
        list.append(button);
    }
    show("phone");
    list.scrollTop = 0;
}

function drawVolume(steps) {
    const volume = JSON.parse(Android.volume(steps));
    $("media-volume").hidden = volume.fixed;
    $("volume").textContent = "VOLUME " + volume.level;
    $("volume").style.setProperty("--level", 100 * volume.level / (volume.max || 1) + "%");
    // Without song info, this is the only sign of whether music is playing.
    if (!state.media.package && state.media.playing !== volume.sound) {
        state.media.playing = volume.sound;
        drawMedia();
    }
}

// ---- Buttons ----

$("zoom-in").onclick = () => map.zoomIn();
$("zoom-out").onclick = () => map.zoomOut();
$("follow").onclick = () => setFollow(!state.follow);
$("gps").onclick = () => {
    if (state.gps.state === "denied") {
        Android.requestLocation();
    }
};
$("target-stop").onclick = () => setTarget("");

for (const button of document.querySelectorAll("#tabs button")) {
    button.onclick = () => button.dataset.view === "setup"
        ? openSetup()
        : show(button.dataset.view);
}
$("mark-here").onclick = () => {
    if (fixIsFresh()) {
        openEditor(null, { latitude: state.fix.latitude, longitude: state.fix.longitude });
    }
};
$("sort").onclick = () => {
    state.sort = state.sort === "name" ? "distance" : "name";
    localStorage.setItem("sort", state.sort);
    drawList();
};

$("edit-cancel").onclick = closeEditor;
$("edit-save").onclick = saveEditor;
$("edit-name").onfocus = () => $("edit-name").select();
$("edit-name").onkeydown = event => {
    if (event.key === "Enter") {
        $("edit-name").blur();
    }
};

$("info-close").onclick = () => show("list");
$("info-goto").onclick = () => {
    setTarget(state.selectedId);
    show("list");
};
$("info-edit").onclick = () => openEditor(byId(state.selectedId));
$("info-delete").onclick = pressDelete;

$("trip-close").onclick = () => show("trips");
$("trip-delete").onclick = pressDeleteTrip;
$("trip-keep").onclick = () => {
    if (!state.shownTrips.delete(state.tripId)) {
        state.shownTrips.add(state.tripId);
    }
    saveShownTrips();
    drawKeep();
};

$("media-previous").onclick = () => Android.mediaCommand("previous");
$("media-toggle").onclick = () => Android.mediaCommand("toggle");
$("media-next").onclick = () => Android.mediaCommand("next");
$("volume-down").onclick = () => drawVolume(-1);
$("volume-up").onclick = () => drawVolume(1);
$("phone-open").onclick = () => {
    const screen = localStorage.getItem("phoneScreen");
    if (screen) {
        openPhone(screen);
    } else {
        choosePhone();
    }
};
$("phone-change").onclick = choosePhone;
$("open-check").onclick = () => show("check");
$("check-close").onclick = openSetup;
$("phone-close").onclick = () => show("media");
$("media-allow").onclick = () => Android.openMediaAccess();
$("media-settings").onclick = () => Android.openAppSettings();

$("load-map").onclick = () => Android.pickMap();
$("no-map-load").onclick = () => Android.pickMap();
$("import").onclick = () => Android.pickImport();
$("export").onclick = () => Android.pickExport();

// ---- Calls from MainActivity ----

window.app = {
    onGps(gps) {
        state.gps = gps;
        if (gps.latitude !== undefined) {
            const first = !state.fix;
            state.fix = gps;
            state.fixTime = Date.now();
            // GPS heading is noise when standing still, so keep the last good one.
            if (gps.bearing !== undefined && gps.speed >= MOVING_MPS) {
                state.bearing = gps.bearing;
            }
            if (state.follow) {
                const here = [gps.latitude, gps.longitude];
                if (first) {
                    // Leaflet drops an animated move that interrupts a zoom.
                    map.setView(here, Math.max(map.getZoom(), 14), { animate: false });
                } else {
                    map.setView(here, map.getZoom());
                }
            }
            if (first && state.view === "list") {
                drawList();
            }
            drawDistances();
        }
        drawDriving();
    },
    onTripProgress(trip) {
        if (trip.point) {
            currentLine.addLatLng(trip.point);
        } else {
            currentLine.setLatLngs([]);
        }
        state.trip = trip;
        if (state.view === "trips") {
            drawCurrentTrip();
        }
    },
    onTripsChanged() {
        loadTrips();
    },
    onMedia(media) {
        state.media = media;
        if (state.view === "media") {
            drawMedia();
        }
    },
    onMapChanged() {
        loadMap();
    },
    onWaypointsChanged() {
        loadWaypoints();
    },
    onBusy(text) {
        $("load-map").disabled = $("no-map-load").disabled = !!text;
        if (text || $("message").textContent.startsWith("Copying")) {
            showMessage(text, true);
        }
    },
    onMessage(text) {
        showMessage(text);
    },
    // Returns true when there was something to close.
    onBack() {
        if (state.view === "edit") {
            closeEditor();
            return true;
        }
        if (state.view !== "list") {
            show({ trip: "trips", phone: "media", check: "setup" }[state.view] || "list");
            return true;
        }
        return false;
    }
};

new ResizeObserver(() => map.invalidateSize()).observe($("map"));
setInterval(drawDriving, 1000);
setInterval(() => {
    if (state.view === "media") {
        drawVolume(0);
    } else if (state.view === "check") {
        fillFacts($("check-facts"), JSON.parse(Android.musicCheck()));
    }
}, 1000);
setFollow(true);
loadMap();
loadWaypoints();
loadTrips();
show("list");
Android.ready();
