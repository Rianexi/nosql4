function (document, previous, userContext, security) {
    if (document._deleted || document._id.indexOf("_design/") === 0) {
        return;
    }

    function reject(message) {
        throw { forbidden: message };
    }

    if (document.schemaVersion !== 2 || !document.data
            || !document.lastModified || !document.lastModified.user
            || !document.lastModified.at || !Array.isArray(document.history)
            || document.history.length === 0) {
        reject("schema v2 and change history are required");
    }
    if (previous && previous.kind !== document.kind) {
        reject("document kind is immutable");
    }
    if (document.data.id !== document._id) {
        reject("id mismatch");
    }

    var data = document.data;
    if (document.kind === "event") {
        if (!data.title || !data.type || !data.dateTime || !data.status
                || !(data.totalSeats > 0) || data.freeSeats < 0
                || data.freeSeats > data.totalSeats || !(data.price >= 0)) {
            reject("invalid event");
        }
        var sold = 0;
        (document.orders || []).forEach(function (order) {
            if (order.eventId !== document._id || !(order.seats > 0)) {
                reject("invalid embedded order");
            }
            if (order.status === "CONFIRMED") {
                sold += order.seats;
            }
        });
        if (data.totalSeats - data.freeSeats !== sold) {
            reject("seat balance mismatch");
        }
    } else if (document.kind === "order") {
        if (!data.eventId || !(data.seats > 0)
                || ["CONFIRMED", "CANCELLED"].indexOf(data.status) < 0) {
            reject("invalid order");
        }
    } else {
        reject("unknown document kind");
    }
}
