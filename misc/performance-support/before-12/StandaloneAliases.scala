// Compiled only into the standalone module of a checkout from before 12.0,
// next to a benchmark fixture written for 12.0. 12.0 made buildServer a member
// of the package spoonbill.standalone; before, it was a member of the object
// spoonbill.server.standalone. With this alias, `import spoonbill.standalone`
// and `standalone.buildServer(...)` compile in both checkouts.
package spoonbill.standalone

export _root_.spoonbill.server.standalone.buildServer
