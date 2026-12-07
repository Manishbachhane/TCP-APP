const net = require("node:net");
const readline = require("node:readline");
const { discoverHostOnce } = require("./lib/wifi-discovery");

const argHost = process.argv[2];
let room = process.argv[3] || "general";

async function startClient() {
  let host = argHost && argHost !== "auto" ? argHost : null;
  let port = Number(process.env.TCP_PORT) || 5000;

  if (!host) {
    console.log("Searching for local Wi-Fi chat host...");
    const found = await discoverHostOnce(1500);
    if (found) {
      host = found.host;
      port = found.tcpPort || port;
      console.log(`Discovered host "${found.name}" at ${host}:${port}`);
    } else {
      host = "127.0.0.1";
    }
  }

  const client = net.createConnection({
    host,
    port,
  });

client.on("connect", () => {
  console.log(`Connected to TCP server at ${host}:${port} in #${room}`);
  client.write(
    JSON.stringify({
      type: "join_tcp",
      room,
      name: "TCP Client",
    }) + "\n"
  );
});

client.on("data", (data) => {
  for (const line of data.toString().split("\n")) {
    if (!line.trim()) continue;
    try {
      const msg = JSON.parse(line);
      if (msg.type === "chat") {
        console.log(`[#${msg.room || "general"}] ${msg.name}: ${msg.text}`);
      }
    } catch {
      console.log("Received:", line);
    }
  }
});

client.on("error", (err) => {
  console.error("TCP client error:", err.message);
});

const rl = readline.createInterface({
  input: process.stdin,
  output: process.stdout,
});

rl.on("line", (text) => {
  if (text.startsWith("/join ")) {
    room = text.slice(6).trim() || "general";
    client.write(
      JSON.stringify({
        type: "join_tcp",
        room,
        name: "TCP Client",
      }) + "\n"
    );
    console.log(`Switched to #${room}`);
    return;
  }

  client.write(
    JSON.stringify({
      type: "chat",
      room,
      name: "TCP Client",
      text,
    }) + "\n"
  );
  });
}

startClient();
