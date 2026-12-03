plugins {
    `base`
}

val kernel = layout.projectDirectory.file("libs/kernel.aar")
val revision = layout.projectDirectory.file("libs/revision.txt")
val pin = layout.projectDirectory.file("../../scripts/go-core.lock.json")
val verifyKernel by tasks.registering {
    inputs.file(kernel)
    inputs.file(revision)
    inputs.file(pin)
    doLast {
        check(kernel.asFile.isFile) {
            "Build the pinned upstream AAR first: powershell -File ../scripts/build-go-core.ps1"
        }
        val expected = groovy.json.JsonSlurper().parse(pin.asFile) as Map<*, *>
        check(revision.asFile.readText().trim() == expected["revision"]) {
            "Go core revision mismatch; rerun scripts/build-go-core.ps1"
        }
    }
}

configurations.maybeCreate("default")
artifacts.add("default", kernel.asFile) {
    type = "aar"
    extension = "aar"
    builtBy(verifyKernel)
}
