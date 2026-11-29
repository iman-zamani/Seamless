package com.example.seamless

import android.app.Activity
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.seamless.ui.theme.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SeamlessApp() {
    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route
    var username by remember { mutableStateOf(TransferManager.username) }
    val context = LocalContext.current

    Column(modifier = Modifier.fillMaxSize().background(BgColor)) {
        // --- HEADER ---
        Column(
            modifier = Modifier.fillMaxWidth().padding(20.dp)
        ) {
            // Top Row: Title and Username Setup
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "SEAMLESS",
                    color = PrimaryPurple,
                    fontWeight = FontWeight.Black,
                    fontSize = 20.sp,
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    modifier = Modifier.width(130.dp).height(50.dp),
                    colors = TextFieldDefaults.outlinedTextFieldColors(
                        focusedBorderColor = PrimaryPurple,
                        unfocusedBorderColor = PrimaryPurple,
                        containerColor = Color(0xFF111111)
                    ),
                    singleLine = true
                )
                Spacer(modifier = Modifier.width(10.dp))
                Button(
                    onClick = {
                        TransferManager.username = username
                        Toast.makeText(context, "Username set", Toast.LENGTH_SHORT).show()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = PrimaryPurple)
                ) { Text("Set") }
            }

            // Bottom Row: Back Button (Only shows if not on main menu)
            if (currentRoute != "menu") {
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "← Back",
                    color = MutedText,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    modifier = Modifier
                        .clickable {
                            // Leaving the sending screen cancels the send; leaving the
                            // receive screen stops receive mode (see ReceiveScreen).
                            if (currentRoute?.startsWith("sending") == true) TransferManager.cancelSending()
                            navController.popBackStack("menu", false)
                        }
                        .padding(vertical = 4.dp, horizontal = 4.dp) // Added padding to make it easier to tap
                )
            }
        }

        // --- MAIN CONTENT AREA ---
        Box(modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 10.dp).background(FrameColor, RoundedCornerShape(15.dp))) {
            NavHost(navController, startDestination = "menu") {
                composable("menu") { MenuScreen(navController) }
                composable("select_files") { SelectFilesScreen(navController) }
                composable("select_device") { SelectDeviceScreen(navController) }
                composable("sending/{ip}/{name}") { backStackEntry ->
                    SendingProgressScreen(
                        ip = backStackEntry.arguments?.getString("ip") ?: "",
                        name = Uri.decode(backStackEntry.arguments?.getString("name") ?: ""),
                        navController = navController
                    )
                }
                composable("receive") { ReceiveScreen() }
            }
        }
    }
}

@Composable
fun CircularProgress(progress: Float, size: Dp = 26.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val pad = 4f
        if (progress >= 1f) {
            drawCircle(color = HoverPurple, radius = size.toPx() / 2 - pad, style = Stroke(width = 6f))
            // Draw checkmark
            drawLine(color = HoverPurple, start = androidx.compose.ui.geometry.Offset(size.toPx()*0.3f, size.toPx()*0.5f),
                end = androidx.compose.ui.geometry.Offset(size.toPx()*0.45f, size.toPx()*0.65f), strokeWidth = 6f, cap = StrokeCap.Round)
            drawLine(color = HoverPurple, start = androidx.compose.ui.geometry.Offset(size.toPx()*0.45f, size.toPx()*0.65f),
                end = androidx.compose.ui.geometry.Offset(size.toPx()*0.7f, size.toPx()*0.35f), strokeWidth = 6f, cap = StrokeCap.Round)
        } else {
            drawCircle(color = Color(0xFF222222), radius = size.toPx() / 2 - pad, style = Stroke(width = 6f))
            drawArc(color = HoverPurple, startAngle = -90f, sweepAngle = progress * 360f, useCenter = false, style = Stroke(width = 6f))
        }
    }
}

// Selected files kept in memory across navigation during the flow (resolved once, off the main thread)
var globalSelectedFiles = listOf<PickedFile>()

@Composable
fun MenuScreen(navController: androidx.navigation.NavController) {
    Column(modifier = Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(modifier = Modifier.height(60.dp))
        Text("What would you like to do?", fontSize = 18.sp, color = TextColor)
        Spacer(modifier = Modifier.height(40.dp))

        Button(
            onClick = { navController.navigate("select_files") },
            modifier = Modifier.width(250.dp).height(70.dp),
            colors = ButtonDefaults.buttonColors(containerColor = PrimaryPurple)
        ) { Text("SEND FILES", fontSize = 16.sp, fontWeight = FontWeight.Bold) }

        Spacer(modifier = Modifier.height(20.dp))

        OutlinedButton(
            onClick = { navController.navigate("receive") },
            modifier = Modifier.width(250.dp).height(70.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = TextColor),
            border = androidx.compose.foundation.BorderStroke(2.dp, PrimaryPurple)
        ) { Text("RECEIVE FILES", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
    }
}

@Composable
fun SelectFilesScreen(navController: androidx.navigation.NavController) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var files by remember { mutableStateOf(globalSelectedFiles) }
    var loading by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { result ->
        if (result.isEmpty()) return@rememberLauncherForActivityResult
        loading = true
        coroutineScope.launch {
            val resolved = withContext(Dispatchers.IO) { result.map { TransferManager.resolveFile(context, it) } }
            files = resolved
            globalSelectedFiles = resolved
            loading = false
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("STEP 1: Choose Files", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = TextColor)
        Spacer(modifier = Modifier.height(10.dp))
        Button(onClick = { launcher.launch("*/*") }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF222222))) {
            Text("+ Browse Files")
        }

        LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth().padding(vertical = 10.dp).background(Color(0xFF111111))) {
            if (loading) {
                item { Text("Reading files…", color = MutedText, modifier = Modifier.padding(8.dp)) }
            }
            items(files) { f ->
                Text(text = "📄 ${f.name} (${TransferManager.formatSize(f.size)})", color = TextColor, modifier = Modifier.padding(8.dp))
            }
        }

        Button(
            onClick = { navController.navigate("select_device") },
            enabled = files.isNotEmpty() && !loading,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            colors = ButtonDefaults.buttonColors(containerColor = PrimaryPurple)
        ) { Text("Next: Select Device →") }
    }
}

@Composable
fun SelectDeviceScreen(navController: androidx.navigation.NavController) {
    val peers by TransferManager.peers.collectAsState()

    // Hold a multicast lock while discovering — otherwise many phones silently drop broadcast replies.
    DisposableEffect(Unit) {
        TransferManager.acquireDiscoveryLock()
        TransferManager.scanNetwork()
        onDispose { TransferManager.releaseDiscoveryLock() }
    }

    Column(modifier = Modifier.fillMaxSize().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("STEP 2: Select Destination", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = TextColor)
        Spacer(modifier = Modifier.height(10.dp))
        Button(onClick = { TransferManager.scanNetwork() }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF222222))) {
            Text("↻ Refresh Network Scan")
        }

        LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth().padding(vertical = 10.dp).background(Color(0xFF111111))) {
            if (peers.isEmpty()) {
                item { Text("Scanning local network...", color = MutedText, modifier = Modifier.padding(10.dp)) }
            }
            items(peers.entries.toList()) { (ip, name) ->
                Button(
                    onClick = { navController.navigate("sending/$ip/${Uri.encode(name)}") },
                    modifier = Modifier.fillMaxWidth().padding(5.dp).height(60.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1A1A1A)),
                    shape = RoundedCornerShape(8.dp)
                ) { Text("💻 $name\n$ip", textAlign = TextAlign.Center) }
            }
        }
    }
}

@Composable
fun SendingProgressScreen(ip: String, name: String, navController: androidx.navigation.NavController) {
    val context = LocalContext.current
    val overallProgress by TransferManager.overallProgress.collectAsState()
    val fileProgress by TransferManager.fileProgress.collectAsState()
    val speed by TransferManager.sendSpeed.collectAsState()
    val files = remember { globalSelectedFiles }

    // One token per visit to this screen, kept across Activity re-creation, so a re-created
    // screen re-attaches to its transfer instead of starting it over.
    val token = rememberSaveable { java.util.UUID.randomUUID().toString() }
    var launched by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (launched && !TransferManager.isCurrentSend(token)) {
            // Restored after the app process was killed: the transfer is gone; don't resend.
            Toast.makeText(context, "The transfer was interrupted", Toast.LENGTH_LONG).show()
            navController.popBackStack("menu", false)
            return@LaunchedEffect
        }
        launched = true
        TransferManager.startSending(token, ip, name, files)
        // Wait for this send to finish (works even if the app was in the background meanwhile).
        when (val result = TransferManager.sendState.first { it.isFinished }) {
            is SendState.Done -> {
                val details = if (result.summary.isNotEmpty()) "\n${result.summary}" else ""
                Toast.makeText(context, "All files sent successfully!$details", Toast.LENGTH_LONG).show()
                globalSelectedFiles = emptyList()
                navController.popBackStack("menu", false)
            }
            is SendState.Failed -> {
                Toast.makeText(context, "Error: ${result.message}", Toast.LENGTH_LONG).show()
                navController.popBackStack("select_device", false)
            }
            else -> {
                // Cancelled. (If the on-screen Cancel/Back was used, this screen is already
                // gone and this code never runs; so this is a cancel from the notification.)
                Toast.makeText(context, "Transfer cancelled", Toast.LENGTH_SHORT).show()
                navController.popBackStack("menu", false)
            }
        }
        TransferManager.acknowledgeSend()
    }

    val cancel = {
        TransferManager.cancelSending()
        navController.popBackStack("menu", false)
    }
    BackHandler { cancel() }

    Column(modifier = Modifier.fillMaxSize().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("Sending to $name...", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = TextColor)
        Text(
            "Total Progress: ${(overallProgress * 100).toInt()}%" + if (speed.isNotEmpty()) "   •   $speed" else "",
            color = MutedText
        )
        LinearProgressIndicator(progress = overallProgress, color = PrimaryPurple, trackColor = Color(0xFF222222), modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp))

        LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth().background(Color(0xFF111111)).padding(10.dp)) {
            itemsIndexed(files) { index, f ->
                val prog = fileProgress.getOrNull(index) ?: 0f
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                    CircularProgress(progress = prog)
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(f.name, color = TextColor, maxLines = 1)
                }
            }
        }

        Button(
            onClick = { cancel() },
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC0392B))
        ) { Text("Cancel Transfer") }
    }
}

@Composable
fun ReceiveScreen() {
    val overallProgress by TransferManager.receiveProgress.collectAsState()
    val status by TransferManager.transferStatus.collectAsState()
    val logs by TransferManager.logs.collectAsState()
    val receiving by TransferManager.isReceiving.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    val ips = remember { TransferManager.getLocalIps() }
    val context = LocalContext.current

    // Receive mode is on while this screen is shown. If it was auto-stopped in the
    // background (after a transfer finished), it restarts when the user comes back.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) TransferManager.startReceiving()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if ((context as? Activity)?.isFinishing == true) {
                // App is closing (e.g. swiped away): don't cut off a transfer in progress;
                // receive mode stops by itself once it's idle.
                TransferManager.onTaskRemoved()
            } else {
                TransferManager.stopReceiving() // user navigated away from this screen
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("📡", fontSize = 40.sp)
        Text(
            if (receiving) "Awaiting Transmissions..." else "Receiving paused",
            fontSize = 20.sp, fontWeight = FontWeight.Bold, color = PrimaryPurple
        )
        Text(
            "Visible as: ${TransferManager.username}\n\nYour IP: ${ips.joinToString(", ")}",
            color = MutedText, textAlign = TextAlign.Center, modifier = Modifier.padding(vertical = 10.dp)
        )

        LinearProgressIndicator(progress = overallProgress, color = PrimaryPurple, trackColor = Color(0xFF222222), modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp))
        Text(status, color = TextColor)
        if (!receiving) {
            Spacer(modifier = Modifier.height(10.dp))
            Button(
                onClick = { TransferManager.startReceiving() },
                colors = ButtonDefaults.buttonColors(containerColor = PrimaryPurple)
            ) { Text("Resume receiving") }
        }

        LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f).padding(top = 20.dp).background(Color(0xFF111111)).border(1.dp, Color(0xFF333333)).padding(10.dp)) {
            items(logs) { log -> Text(log, color = MutedText, fontSize = 14.sp) }
        }
    }
}
