import api from "./axios";

// Reports for one route: what happened to the requests sent through it.
export const getReport = (routeId, window = "24h") =>
  api.get(`/routes/${routeId}/report`, { params: { window } });

export const getRequests = (routeId, params = {}) =>
  api.get(`/routes/${routeId}/requests`, { params });

export const getRequest = (routeId, requestId) =>
  api.get(`/routes/${routeId}/requests/${requestId}`);
