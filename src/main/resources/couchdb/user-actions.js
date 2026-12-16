function (document) {
    if (document.kind === "event") {
        (document.history || []).forEach(function (change) {
            emit([change.user, change.action], 1);
        });
    }
}
