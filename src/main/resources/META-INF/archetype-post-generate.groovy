// Batch generation may bypass descriptor validationRegex; validate before reporting success.
def artifact = request.artifactId
if (!(artifact ==~ /[a-z][a-z0-9-]{1,39}/)) {
    throw new IllegalArgumentException('artifactId must contain 2-40 lowercase letters, digits or hyphens and start with a letter')
}
def database = request.properties.getProperty('databaseName', 'auto')
if (database == 'auto') {
    database = artifact.replace('-', '_')
}
if (!(database ==~ /[a-z][a-z0-9_]{0,47}/)) {
    throw new IllegalArgumentException('databaseName must contain 1-48 lowercase letters, digits or underscores and start with a letter')
}
if (database in ['mysql', 'sys', 'information_schema', 'performance_schema', 'nacos_config', 'xxl_job']) {
    throw new IllegalArgumentException('databaseName conflicts with a system or middleware database: ' + database)
}
println('Generated database: ' + database)

def packageSegment = artifact.replace('-', '_')
def reservedNames = ('abstract assert boolean break byte case catch char class const continue default ' +
        'do double else enum extends final finally float for goto if implements import instanceof int ' +
        'interface long native new package private protected public return short static strictfp super ' +
        'switch synchronized this throw throws transient try void volatile while true false null').split(' ') as Set
// Resolve once for declarations, imports, entry points, documentation and directories.
// Reject literal wizard expressions instead of evaluating user-supplied code.
def requestedPackage = request.package
if (requestedPackage == null || requestedPackage.trim().isEmpty()) {
    requestedPackage = 'auto'
}
def expectedPackage = requestedPackage == 'auto' ? request.groupId + '.' + packageSegment : requestedPackage
if (!(expectedPackage ==~ /[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)*/)
        || expectedPackage.split('\\.').any { it == '_' || reservedNames.contains(it) }) {
    throw new IllegalArgumentException('Invalid Java package: ' + expectedPackage + '; use package=auto or a valid dotted Java package name')
}

def generated = new File(request.outputDirectory, request.artifactId).canonicalFile
def outputRoot = new File(request.outputDirectory).canonicalFile.toPath()
if (!generated.toPath().startsWith(outputRoot) || generated.toPath() == outputRoot) {
    throw new IOException('Generated project must be inside outputDirectory')
}
['types', 'api', 'domain', 'infrastructure', 'trigger', 'app'].each { module ->
    def sourceSets = module == 'app' ? ['main', 'test'] : ['main']
    sourceSets.each { sourceSet ->
        def javaRoot = new File(generated, "app-backend/${artifact}-${module}/src/${sourceSet}/java").canonicalFile
        def source = new File(javaRoot, 'com/rain/project_template').canonicalFile
        def target = new File(javaRoot, expectedPackage.replace('.', '/')).canonicalFile
        if (!source.toPath().startsWith(generated.toPath()) || !target.toPath().startsWith(generated.toPath())) {
            throw new IOException('Source package must stay inside generated project')
        }
        if (!source.isDirectory()) {
            throw new IOException('Missing template source directory: ' + source)
        }
        if (source != target) {
            // Stage first so ancestor/descendant packages cannot collide with source files.
            def staging = java.nio.file.Files.createTempDirectory(javaRoot.toPath(), '.archetype-package-')
            def stagedSource = staging.resolve('sources')
            java.nio.file.Files.move(source.toPath(), stagedSource)
            def sourceFiles = []
            stagedSource.toFile().eachFileRecurse(groovy.io.FileType.FILES) { sourceFiles.add(it) }
            sourceFiles.each { file ->
                def destination = target.toPath().resolve(stagedSource.relativize(file.toPath()))
                java.nio.file.Files.createDirectories(destination.parent)
                java.nio.file.Files.move(file.toPath(), destination)
            }
            // Remove only empty directories, leaving relocated sources untouched.
            def directories = []
            javaRoot.eachDirRecurse { directories.add(it) }
            directories.sort { a, b -> b.toPath().nameCount <=> a.toPath().nameCount }.each { directory ->
                if (directory.list().length == 0 && !directory.delete()) {
                    throw new IOException('Cannot remove empty package directory: ' + directory)
                }
            }
        }
    }
}
println('Generated Maven groupId: ' + request.groupId + '; Java package: ' + expectedPackage)

// Archetype requires a root pom during generation; the project reactor lives in app-backend/.
def descriptor = new File(generated, 'pom.xml')
assert new File(generated, 'app-backend/pom.xml').isFile()
assert descriptor.parentFile == generated
if (descriptor.exists() && !descriptor.delete()) {
    throw new IOException('Cannot remove generation-only root pom.xml')
}

def ignoreTemplate = new File(generated, 'gitignore.template')
assert ignoreTemplate.isFile()
if (!ignoreTemplate.renameTo(new File(generated, '.gitignore'))) {
    throw new IOException('Cannot create .gitignore')
}

// Maven uses host-native line endings while filtering. Linux container entrypoints
// must receive LF even when the project is generated by IDEA on Windows.
generated.eachFileRecurse(groovy.io.FileType.FILES) { file ->
    if (file.name.endsWith('.java') || file.name == 'pom.xml' || file.name == 'README.md') {
        def content = file.getText('UTF-8')
        if (content.contains('__javaPackage__')) {
            file.setText(content.replace('__javaPackage__', expectedPackage), 'UTF-8')
        }
    }
    if (file.name.endsWith('.sh')) {
        def content = file.getText('UTF-8')
        file.setText(content.replace('\r\n', '\n').replace('\r', '\n'), 'UTF-8')
    }
}
