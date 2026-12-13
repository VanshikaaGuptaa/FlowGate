import api from "./axios";

// A route = one target URL + one shared rate limit. API keys live under a route.
export const getRoutes = () => api.get("/routes");

export const createRoute = (route) => api.post("/routes", route);

export const updateRoute = (id, route) => api.put(`/routes/${id}`, route);

export const deleteRoute = (id, deleteKeys = false) =>
  api.delete(`/routes/${id}`, { params: { deleteKeys } });

export const createKey = (routeId, name, queueCap) =>
  api.post(`/routes/${routeId}/keys`, { name, queueCap: queueCap || null });

export const deleteKey = (routeId, keyId) =>
  api.delete(`/routes/${routeId}/keys/${keyId}`);
