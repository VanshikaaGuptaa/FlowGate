import { useState } from "react";
import Login from "./pages/Login";
import Dashboard from "./pages/Dashboard";
import MetricsPage from "./pages/MetricsPage";
import ReportPage from "./pages/ReportPage";
import LandingPage from "./pages/LandingPage";

function App() {
  const [authenticated, setAuthenticated] = useState(() => !!localStorage.getItem("token"));
  const [selectedApi, setSelectedApi] = useState(null);
  const [reportRoute, setReportRoute] = useState(null);
  const [showLogin, setShowLogin] = useState(false);

  const handleLogout = () => {
    localStorage.removeItem("token");
    setAuthenticated(false);
    setSelectedApi(null);
    setReportRoute(null);
    setShowLogin(false);
  };

  if (!authenticated) {
    if (!showLogin) {
      return <LandingPage onGetStarted={() => setShowLogin(true)} />;
    }

    return <Login onSuccess={() => setAuthenticated(true)} />;
  }

  if (selectedApi) {
    return (
      <MetricsPage
        api={selectedApi}
        onBack={() => setSelectedApi(null)}
      />
    );
  }

  if (reportRoute) {
    return <ReportPage route={reportRoute} onBack={() => setReportRoute(null)} />;
  }

  return (
    <Dashboard
      onLogout={handleLogout}
      onSelectApi={setSelectedApi}
      onOpenReport={setReportRoute}
    />
  );
}

export default App;