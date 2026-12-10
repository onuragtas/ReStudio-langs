// Command ids prints new random IDs. It uses a module from outside the project.
package main

import (
	"fmt"
	"strings"

	"github.com/google/uuid"
)

func main() {
	count := 2
	count = count + 1
	for i := 0; i < count; i++ {
		id := uuid.New()
		fmt.Println(strings.ToUpper(id.String()))
		fmt.Println(strings.Repeat("-", count))
	}
}
