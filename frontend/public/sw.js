// Shows a notification when the server sends an empty push. The text is fetched only when the app is open, so nothing about clients passes through the push service.
self.addEventListener("push", (event) => {
  event.waitUntil(self.registration.showNotification("TaxPilot AI", { body: "You have a new update. Open TaxPilot to read it.", icon: "/favicon.svg", tag: "taxpilot", data: "/" }));
});
self.addEventListener("notificationclick", (event) => {
  event.notification.close();
  event.waitUntil(self.clients.matchAll({ type: "window" }).then((open) => (open.length ? open[0].focus() : self.clients.openWindow("/"))));
});
