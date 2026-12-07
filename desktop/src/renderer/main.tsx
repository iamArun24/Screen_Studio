import { createRoot } from "react-dom/client";
import { App } from "./App";
import { Hud } from "./Hud";
import "./styles.css";

const isHud = window.location.hash === "#hud";
if (isHud) document.documentElement.classList.add("hud-mode");
createRoot(document.getElementById("root")!).render(isHud ? <Hud /> : <App />);
